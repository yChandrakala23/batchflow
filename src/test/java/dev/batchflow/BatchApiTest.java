package dev.batchflow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import dev.batchflow.job.BatchRepository;
import dev.batchflow.job.Job;
import dev.batchflow.job.JobQueue;
import dev.batchflow.limit.TokenLimiter;
import java.time.Duration;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

@AutoConfigureMockMvc
@WithMockUser
class BatchApiTest extends IntegrationTest {
    @Autowired
    MockMvc http;
    @Autowired
    BatchRepository batches;
    @Autowired
    JobQueue queue;
    @Autowired
    TokenLimiter limiter;

    @Test
    void submitsABatchAndReportsProgress() throws Exception {
        String location = http.perform(post("/batches").with(csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"prompts\": [\"a\", \"b\", \"c\"]}"))
                .andExpect(status().isAccepted())
                .andReturn().getResponse().getHeader("Location");
        http.perform(get(location)).andExpect(status().isOk()).andExpect(jsonPath("$.jobs.PENDING").value(3));
    }

    @Test
    void rejectsEmptyBatchesAndBlankPrompts() throws Exception {
        for (String body : new String[] {"{}", "{\"prompts\": []}", "{\"prompts\": [\" \"]}"}) {
            http.perform(post("/batches").with(csrf()).contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isBadRequest());
        }
    }

    @Test
    void unknownBatchIsNotFound() throws Exception {
        http.perform(get("/batches/00000000-0000-0000-0000-000000000000")).andExpect(status().isNotFound());
    }

    private ResultActions submit(String key, String prompts) throws Exception {
        return http.perform(post("/batches").with(csrf()).header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON).content("{\"prompts\": " + prompts + "}"));
    }

    @Test
    void resendingWithTheSameKeyReturnsTheOriginalBatch() throws Exception {
        String first = submit("order-1", "[\"a\", \"b\"]").andExpect(status().isAccepted())
                .andReturn().getResponse().getHeader("Location");
        String second = submit("order-1", "[\"a\", \"b\"]").andExpect(status().isAccepted())
                .andReturn().getResponse().getHeader("Location");

        assertThat(second).isEqualTo(first);
        assertThat(db.queryForObject("SELECT count(*) FROM jobs", Long.class)).isEqualTo(2);
    }

    @Test
    void reusingAKeyForDifferentPromptsIsRejected() throws Exception {
        submit("order-1", "[\"ab\", \"c\"]").andExpect(status().isAccepted());
        submit("order-1", "[\"a\", \"bc\"]").andExpect(status().is(422));
        submit("k".repeat(201), "[\"a\"]").andExpect(status().isBadRequest());
    }

    @Test
    void simultaneousRequestsWithTheSameKeyCreateOneBatch() throws Exception {
        List<String> prompts = Collections.nCopies(200, "a");
        ExecutorService threads = Executors.newFixedThreadPool(8);
        try {
            Callable<UUID> create = () -> batches.create(null, prompts, "same");
            Set<UUID> ids = new HashSet<>();
            for (Future<UUID> id : threads.invokeAll(Collections.nCopies(8, create))) {
                ids.add(id.get());
            }
            assertThat(ids).hasSize(1);
        } finally {
            threads.shutdownNow();
        }
        assertThat(db.queryForObject("SELECT count(*) FROM jobs", Long.class)).isEqualTo(200);
    }

    @Test
    void resultsAreReadPageByPage() throws Exception {
        UUID id = batches.create(List.of("a", "b", "c"));
        batches.create(List.of("other batch"));
        db.update("UPDATE jobs SET status = 'DONE', result = 'answer' WHERE id = 1");

        http.perform(get("/batches/" + id + "/results?limit=2")).andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2)).andExpect(jsonPath("$[0].result").value("answer"));
        http.perform(get("/batches/" + id + "/results?limit=2&after=2"))
                .andExpect(jsonPath("$.length()").value(1)).andExpect(jsonPath("$[0].prompt").value("c"));
        http.perform(get("/batches/" + id + "/results?limit=1001")).andExpect(status().isBadRequest());
    }

    @Test
    void batchesAreListedNewestFirstPageByPage() throws Exception {
        for (String name : List.of("one", "two", "three")) batches.create(name, List.of("a"), null);

        String page = http.perform(get("/batches?limit=2")).andExpect(status().isOk())
                .andExpect(jsonPath("$[*].name").value(Matchers.contains("three", "two")))
                .andReturn().getResponse().getContentAsString();
        String last = JsonPath.read(page, "$[1].id");
        http.perform(get("/batches?limit=2&before=" + last)).andExpect(jsonPath("$[*].name").value(Matchers.contains("one")));
    }

    @Test
    void retryingGivesOnlyDeadJobsNewAttempts() throws Exception {
        UUID id = batches.create(List.of("a", "b"));
        db.update("UPDATE jobs SET status = 'DEAD', failures = 5, finished_at = now() WHERE id = 1");
        db.update("UPDATE jobs SET status = 'DONE' WHERE id = 2");

        http.perform(post("/batches/" + id + "/retry").with(csrf())).andExpect(jsonPath("$.jobs").value(1));

        assertThat(batches.progress(id)).contains(Map.of("PENDING", 1L, "DONE", 1L));
        assertThat(queue.claim(1, Duration.ofSeconds(30)).get(0).failures()).isZero();
    }

    @Test
    void cancellingStopsUnfinishedJobsAndDiscardsLateReplies() throws Exception {
        UUID id = batches.create(List.of("a", "b"));
        Job running = queue.claim(1, Duration.ofSeconds(30)).get(0);

        http.perform(post("/batches/" + id + "/cancel").with(csrf())).andExpect(jsonPath("$.jobs").value(2));

        assertThat(queue.complete(running, "late", 1, 1)).isFalse();
        assertThat(queue.retryLater(running, "late", Duration.ZERO)).isFalse();
        assertThat(queue.claim(10, Duration.ofSeconds(30))).isEmpty();
        assertThat(batches.progress(id)).contains(Map.of("CANCELLED", 2L));
    }

    @Test
    void csvQuotesTextAndDisarmsFormulas() throws Exception {
        UUID id = batches.create(List.of("say \"hi\",\nplease", "=1+1"));

        String csv = http.perform(get("/batches/" + id + "/results.csv")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        assertThat(csv).contains("1,PENDING,\"say \"\"hi\"\",\nplease\",,\r\n").contains("2,PENDING,\"'=1+1\",,\r\n");
    }

    @Test
    void aFullQueueRefusesNewBatches() throws Exception {
        batches.create(null, List.of("a"), null);
        db.update("INSERT INTO jobs (batch_id, prompt) SELECT batch_id, 'a' FROM jobs, generate_series(1, 100000)");

        submit("order-1", "[\"a\"]").andExpect(status().isTooManyRequests()).andExpect(header().exists("Retry-After"));
    }

    @Test
    void theOverviewCountsJobsTokensAndTheLastHour() throws Exception {
        UUID id = batches.create(List.of("a", "b", "c"));
        queue.complete(queue.claim(1, Duration.ofSeconds(30)).get(0), "ok", 7, 3);
        queue.giveUp(queue.claim(1, Duration.ofSeconds(30)).get(0), "400");
        limiter.reserve("x", 500);
        http.perform(get("/batches/" + id)).andExpect(jsonPath("$.inputTokens").value(7))
                .andExpect(jsonPath("$.outputTokens").value(3));
        Thread.sleep(1600); // the overview is cached for this long

        http.perform(get("/overview")).andExpect(status().isOk())
                .andExpect(jsonPath("$.pending").value(1)).andExpect(jsonPath("$.running").value(0))
                .andExpect(jsonPath("$.tokens.used").value(500)).andExpect(jsonPath("$.lastHour.length()").value(60))
                .andExpect(jsonPath("$.lastHour[*].done").value(Matchers.hasItem(1)))
                .andExpect(jsonPath("$.lastHour[*].failed").value(Matchers.hasItem(1)));
    }
}
