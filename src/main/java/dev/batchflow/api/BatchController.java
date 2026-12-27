package dev.batchflow.api;

import dev.batchflow.BatchflowProperties;
import dev.batchflow.job.BatchRepository;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;
import java.io.IOException;
import java.io.PrintWriter;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/batches")
public class BatchController {
    private static final int PAGE = 500;

    public record SubmitRequest(@Size(max = 200) String name,
            @NotEmpty @Size(max = 10_000) List<@NotBlank @Size(max = 20_000) String> prompts) {}

    private final BatchRepository batches;
    private final BatchflowProperties props;

    public BatchController(BatchRepository batches, BatchflowProperties props) {
        this.batches = batches;
        this.props = props;
    }

    /**
     * 202: the jobs are saved, but not processed yet. Clients that may resend a request should set an
     * Idempotency-Key header: a repeat then returns the original batch.
     */
    @PostMapping
    ResponseEntity<?> submit(@Valid @RequestBody SubmitRequest request,
            @RequestHeader(name = "Idempotency-Key", required = false) @Size(min = 1, max = 200) String key) {
        if (batches.queued() >= props.maxQueuedJobs()) {
            return ResponseEntity.status(429).header("Retry-After", "30").body(ProblemDetail.forStatusAndDetail(
                    HttpStatusCode.valueOf(429), "Too many jobs are waiting. Try again later."));
        }
        String name = request.name() == null || request.name().isBlank() ? null : request.name().strip();
        UUID id = batches.create(name, request.prompts(), key);
        return ResponseEntity.accepted().location(URI.create("/batches/" + id)).body(batches.find(id).orElseThrow());
    }

    @ExceptionHandler
    ProblemDetail keyReused(BatchRepository.KeyReusedException e) {
        return ProblemDetail.forStatusAndDetail(HttpStatusCode.valueOf(422),
                "This Idempotency-Key was already used with different prompts");
    }

    /** Newest first. For the next page, pass the last id received as {@code before}. */
    @GetMapping
    List<BatchRepository.Batch> list(@RequestParam(required = false) UUID before,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int limit) {
        return batches.newest(before, limit);
    }

    @GetMapping("/{id}")
    ResponseEntity<BatchRepository.Batch> get(@PathVariable UUID id) {
        return ResponseEntity.of(batches.find(id));
    }

    /** One page of jobs. For the next page, pass the last id received as {@code after}; an empty page is the end. */
    @GetMapping("/{id}/results")
    List<BatchRepository.Result> results(@PathVariable UUID id, @RequestParam(required = false) String status,
            @RequestParam(defaultValue = "0") long after, @RequestParam(defaultValue = "100") @Min(1) @Max(1000) int limit) {
        return batches.results(id, status, after, limit);
    }

    @PostMapping("/{id}/retry")
    Map<String, Integer> retry(@PathVariable UUID id) {
        return Map.of("jobs", batches.retryDead(id));
    }

    @PostMapping("/{id}/cancel")
    Map<String, Integer> cancel(@PathVariable UUID id) {
        return Map.of("jobs", batches.cancel(id));
    }

    /** All jobs as a CSV file, read and sent page by page so that a large batch does not fill the memory. */
    @GetMapping("/{id}/results.csv")
    void csv(@PathVariable UUID id, HttpServletResponse response) throws IOException {
        response.setContentType("text/csv;charset=UTF-8");
        response.setHeader("Content-Disposition", "attachment; filename=\"batch-" + id + ".csv\"");
        PrintWriter out = response.getWriter();
        out.print("\uFEFFid,status,prompt,result,error\r\n"); // the first character tells Excel that this is UTF-8
        long after = 0;
        for (List<BatchRepository.Result> page; !(page = batches.results(id, null, after, PAGE)).isEmpty(); ) {
            for (BatchRepository.Result job : page) {
                out.print(job.id() + "," + job.status() + "," + cell(job.prompt()) + "," + cell(job.result()) + ","
                        + cell(job.lastError()) + "\r\n");
            }
            after = page.get(page.size() - 1).id();
        }
    }

    /** Text that a spreadsheet would run as a formula gets a leading apostrophe. */
    static String cell(String text) {
        if (text == null) return "";
        String safe = !text.isEmpty() && "=+-@\t\r".indexOf(text.charAt(0)) >= 0 ? "'" + text : text;
        return '"' + safe.replace("\"", "\"\"") + '"';
    }
}
