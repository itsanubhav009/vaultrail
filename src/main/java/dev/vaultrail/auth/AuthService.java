package dev.vaultrail.auth;

import dev.vaultrail.common.ApiException;
import dev.vaultrail.common.ErrorCode;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

@Service
class AuthService {
    /** BCrypt reads only the first 72 bytes of its input, so a longer password is refused, not cut. */
    private static final int BCRYPT_MAX_BYTES = 72;

    private final UserRepository users;
    private final PasswordEncoder passwords;
    private final TokenService tokens;
    private final Clock clock;
    private final String unknownUserHash;

    AuthService(UserRepository users, PasswordEncoder passwords, TokenService tokens, Clock clock) {
        this.users = users;
        this.passwords = passwords;
        this.tokens = tokens;
        this.clock = clock;
        this.unknownUserHash = passwords.encode(UUID.randomUUID().toString());
    }

    UUID register(String email, String password, Role role) {
        if (password.getBytes(StandardCharsets.UTF_8).length > BCRYPT_MAX_BYTES) {
            throw new ApiException(ErrorCode.INVALID_PASSWORD, "The password must be at most 72 bytes long.");
        }
        try {
            return users.saveAndFlush(new User(normalize(email), passwords.encode(password), role, clock.instant()))
                    .id();
        } catch (DataIntegrityViolationException e) {
            if (String.valueOf(e.getMessage()).contains("users_email_key")) {
                throw new ApiException(ErrorCode.EMAIL_TAKEN, "This email is already registered.");
            }
            throw e;
        }
    }

    String login(String email, String password) {
        Optional<User> user = users.findByEmail(normalize(email));
        // Hash even when the user does not exist. Otherwise the fast answer would reveal which
        // emails are registered.
        String hash = user.map(User::passwordHash).orElse(unknownUserHash);
        boolean matches = passwords.matches(password, hash);
        if (user.isEmpty() || !matches) {
            throw new ApiException(ErrorCode.BAD_CREDENTIALS, "Wrong email or password.");
        }
        return tokens.issue(user.get());
    }

    private static String normalize(String email) {
        return email.strip().toLowerCase(Locale.ROOT);
    }
}
