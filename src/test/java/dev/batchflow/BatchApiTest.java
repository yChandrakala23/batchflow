package dev.batchflow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.batchflow.job.BatchRepository;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

@AutoConfigureMockMvc
class BatchApiTest extends IntegrationTest {
    @Autowired
    MockMvc http;
    @Autowired
    BatchRepository batches;

    @Test
    void submitsABatchAndReportsProgress() throws Exception {
        String location = http.perform(post("/batches").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"prompts\": [\"a\", \"b\", \"c\"]}"))
                .andExpect(status().isAccepted())
                .andReturn().getResponse().getHeader("Location");
        http.perform(get(location)).andExpect(status().isOk()).andExpect(jsonPath("$.jobs.PENDING").value(3));
    }

    @Test
    void rejectsEmptyBatchesAndBlankPrompts() throws Exception {
        for (String body : new String[] {"{}", "{\"prompts\": []}", "{\"prompts\": [\" \"]}"}) {
            http.perform(post("/batches").contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isBadRequest());
        }
    }

    @Test
    void unknownBatchIsNotFound() throws Exception {
        http.perform(get("/batches/00000000-0000-0000-0000-000000000000")).andExpect(status().isNotFound());
    }

    private ResultActions submit(String key, String prompts) throws Exception {
        return http.perform(post("/batches").header("Idempotency-Key", key)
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
            Callable<UUID> create = () -> batches.create(prompts, "same");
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
}
