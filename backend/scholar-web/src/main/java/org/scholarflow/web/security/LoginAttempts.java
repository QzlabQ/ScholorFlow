package org.scholarflow.web.security;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.function.Supplier;
import org.scholarflow.auth.api.SessionGrant;
import org.scholarflow.auth.api.UnauthenticatedException;

/** 同一网站进程内按规范登录名串行核验，失败时只记录时间，不保留请求内容。 */
public final class LoginAttempts {
    private static final Duration WINDOW = Duration.ofMinutes(15);
    private final Clock clock;
    private final Stripe[] stripes = new Stripe[128];

    public LoginAttempts(Clock clock) {
        this.clock = clock;
        java.util.Arrays.setAll(stripes, i -> new Stripe());
    }

    public SessionGrant login(String name, Supplier<SessionGrant> verify) {
        String key = name.strip().toLowerCase(Locale.ROOT);
        return stripes[Math.floorMod(key.hashCode(), stripes.length)].login(key, verify);
    }

    private final class Stripe {
        private final LinkedHashMap<String, ArrayDeque<Instant>> failures =
                new LinkedHashMap<>(16, 0.75f, true);

        synchronized SessionGrant login(String key, Supplier<SessionGrant> verify) {
            Instant now = clock.instant();
            var times = failures.get(key);
            if (times != null) {
                while (!times.isEmpty() && !times.getFirst().plus(WINDOW).isAfter(now))
                    times.removeFirst();
                if (times.size() >= 5)
                    throw new Limited(Duration.between(now, times.getFirst().plus(WINDOW)));
            }
            try {
                var result = verify.get();
                failures.remove(key);
                return result;
            } catch (UnauthenticatedException invalid) {
                failures.computeIfAbsent(key, k -> new ArrayDeque<>()).addLast(clock.instant());
                if (failures.size() > 512) failures.pollFirstEntry();
                throw invalid;
            }
        }
    }

    public static final class Limited extends RuntimeException {
        private final int seconds;

        Limited(Duration remaining) {
            seconds = (int) remaining.getSeconds() + (remaining.getNano() > 0 ? 1 : 0);
        }

        public int seconds() {
            return seconds;
        }
    }
}
