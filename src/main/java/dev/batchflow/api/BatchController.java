package dev.batchflow.api;

import dev.batchflow.job.BatchRepository;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;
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
    public record SubmitRequest(@NotEmpty @Size(max = 10_000) List<@NotBlank @Size(max = 20_000) String> prompts) {}

    public record BatchResponse(UUID id, Map<String, Long> jobs) {}

    private final BatchRepository batches;

    public BatchController(BatchRepository batches) {
        this.batches = batches;
    }

    /**
     * 202: the jobs are saved, but not processed yet. Clients that may resend a request should set an
     * Idempotency-Key header: a repeat then returns the original batch.
     */
    @PostMapping
    ResponseEntity<BatchResponse> submit(@Valid @RequestBody SubmitRequest request,
            @RequestHeader(name = "Idempotency-Key", required = false) @Size(min = 1, max = 200) String key) {
        UUID id = batches.create(request.prompts(), key);
        return ResponseEntity.accepted().location(URI.create("/batches/" + id))
                .body(new BatchResponse(id, batches.progress(id).orElseThrow()));
    }

    @ExceptionHandler
    ProblemDetail keyReused(BatchRepository.KeyReusedException e) {
        return ProblemDetail.forStatusAndDetail(HttpStatusCode.valueOf(422),
                "This Idempotency-Key was already used with different prompts");
    }

    @GetMapping("/{id}")
    ResponseEntity<BatchResponse> get(@PathVariable UUID id) {
        return ResponseEntity.of(batches.progress(id).map(jobs -> new BatchResponse(id, jobs)));
    }

    /** One page of jobs. For the next page, pass the last id received as {@code after}; an empty page is the end. */
    @GetMapping("/{id}/results")
    List<BatchRepository.Result> results(@PathVariable UUID id, @RequestParam(defaultValue = "0") long after,
            @RequestParam(defaultValue = "100") @Min(1) @Max(1000) int limit) {
        return batches.results(id, after, limit);
    }
}
