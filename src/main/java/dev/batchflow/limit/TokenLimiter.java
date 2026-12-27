package dev.batchflow.limit;

import dev.batchflow.BatchflowProperties;
import java.util.List;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

/**
 * Keeps all workers together under the provider's limit of tokens per time window.
 *
 * <p>A reservation counts from before its call starts until one window after the call ends. So whenever the provider
 * counts a call's tokens, they are inside our total, and the limit holds as long as no call uses more than it
 * reserved. If a worker dies, its reservation stays until its call must be over, plus one window.
 */
@Component
public class TokenLimiter {
    /** The braces put all keys on the same node if Redis runs as a cluster. */
    private static final List<String> KEYS =
            List.of("{batchflow:tokens}:meta", "{batchflow:tokens}:expiry", "{batchflow:tokens}:amounts");
    private static final RedisScript<Long> RESERVE = RedisScript.of(new ClassPathResource("lua/reserve.lua"), Long.class);
    private static final RedisScript<Long> SETTLE = RedisScript.of(new ClassPathResource("lua/settle.lua"), Long.class);
    private static final RedisScript<Long> USAGE = RedisScript.of(new ClassPathResource("lua/usage.lua"), Long.class);
    public static final long NEVER = -1;

    private final StringRedisTemplate redis;
    private final BatchflowProperties props;

    public TokenLimiter(StringRedisTemplate redis, BatchflowProperties props) {
        this.redis = redis;
        this.props = props;
    }

    /** @return 0 if reserved, {@link #NEVER} if it exceeds the whole limit, otherwise ms to wait before asking again */
    public long reserve(String id, long tokens) {
        return redis.execute(RESERVE, KEYS, id, "" + tokens, "" + props.tokenLimit(),
                "" + props.tokenWindow().toMillis(), "" + props.providerTimeout().toMillis());
    }

    /** Corrects a reservation to the tokens the call really used. Safe to repeat. */
    public void settle(String id, long tokens) {
        redis.execute(SETTLE, KEYS, id, "" + tokens, "" + props.tokenWindow().toMillis());
    }

    /** Tokens that count towards the limit now, or -1 during the wait after Redis started empty. */
    public long used() {
        return redis.execute(USAGE, KEYS);
    }

    /** Gives back a reservation whose call was never made. */
    public void cancel(String id) {
        settle(id, 0);
    }
}
