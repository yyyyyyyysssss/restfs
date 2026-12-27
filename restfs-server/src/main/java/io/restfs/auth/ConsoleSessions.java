package io.restfs.auth;

import io.restfs.api.ApiException;
import io.restfs.api.ErrorCode;
import io.restfs.support.SecureRandomUtils;
import jakarta.servlet.http.*;
import org.apache.commons.codec.digest.HmacAlgorithms;
import org.apache.commons.codec.digest.HmacUtils;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseCookie;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;

@RestController
@RequestMapping("/api/v1/admin/auth")
class ConsoleSessions {
    static final String LOGIN = "/api/v1/admin/auth/login";
    private static final String COOKIE = "restfs_console";
    private final String key;
    private final boolean secure;
    private final Map<String, Attempts> attempts = new LinkedHashMap<>() {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Attempts> entry) { return size() > 2048; }
    };

    ConsoleSessions(@Value("${restfs.auth.admin-token:}") String key,
                    @Value("${restfs.console.secure-cookie:true}") boolean secure) {
        this.key = key;
        this.secure = secure;
    }

    record Attempts(long minute, int count) {}
    record Login(String token) {
        @Override public String toString() { return "Login[redacted]"; }
    }
    record Session(String operator, String csrf, long expiresAt) {}

    private String mac(String data) {
        return new HmacUtils(HmacAlgorithms.HMAC_SHA_256, key).hmacHex("console-v1:" + data);
    }

    private static boolean equal(String expected, String value) {
        return value != null && MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                value.getBytes(StandardCharsets.UTF_8));
    }

    private void cookie(HttpServletRequest req, HttpServletResponse res, String value, long age) {
        res.addHeader("Set-Cookie", ResponseCookie.from(COOKIE, value).path(req.getContextPath() + "/api/v1/admin")
                .maxAge(age).secure(req.isSecure() || secure).httpOnly(true).sameSite("Strict").build().toString());
    }

    @PostMapping(value = "/login", consumes = "application/json")
    Session login(@RequestBody Login input, HttpServletRequest req, HttpServletResponse res) {
        io.restfs.support.RequestLog.auth("admin_login");
        if (key.isBlank()) throw Access.denied();
        long now = Instant.now().getEpochSecond();
        synchronized (attempts) {
            var previous = attempts.get(req.getRemoteAddr());
            int n = previous == null || previous.minute() != now / 60 ? 0 : previous.count();
            if (n >= 8) throw new ApiException(ErrorCode.RATE_LIMITED, "Try again in a minute");
            if (!equal(key, input.token())) {
                attempts.put(req.getRemoteAddr(), new Attempts(now / 60, n + 1));
                throw Access.invalid();
            }
            attempts.remove(req.getRemoteAddr());
        }
        String csrf = SecureRandomUtils.newId();
        String data = (now + 7200) + "." + csrf;
        cookie(req, res, data + "." + mac(data), 7200);
        return new Session("admin", csrf, now + 7200);
    }

    void authorize(HttpServletRequest req, boolean read) {
        if (key.isBlank() || req.getCookies() == null) throw Access.invalid();
        for (var cookie : req.getCookies()) {
            if (!cookie.getName().equals(COOKIE)) continue;
            var parts = cookie.getValue().split("[.]", -1);
            if (parts.length != 3 || !parts[0].matches("[0-9]{1,12}")
                    || Long.parseLong(parts[0]) <= Instant.now().getEpochSecond()
                    || !equal(mac(parts[0] + "." + parts[1]), parts[2])) throw Access.invalid();
            if (!read && !equal(parts[1], req.getHeader("X-RestFS-CSRF"))) throw Access.denied();
            req.setAttribute(COOKIE, new Session("admin", parts[1], Long.parseLong(parts[0])));
            return;
        }
        throw Access.invalid();
    }

    @GetMapping("/me")
    Session me(HttpServletRequest req) { return (Session) req.getAttribute(COOKIE); }

    @PostMapping("/logout")
    void logout(HttpServletRequest req, HttpServletResponse res) { cookie(req, res, "", 0); }
}
