package com.intranet.cic.services.impl;

import com.intranet.cic.dtos.LoginDTO;
import com.intranet.cic.dtos.LoginResponseDTO;
import com.intranet.cic.entities.AuditLog;
import com.intranet.cic.entities.User;
import com.intranet.cic.execeptions.IntranetException;
import com.intranet.cic.repositories.UserRepository;
import com.intranet.cic.services.AuditLogService;
import com.intranet.cic.services.AuthService;
import com.intranet.cic.services.impl.LoginAttemptService;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import jakarta.annotation.PostConstruct;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import javax.crypto.SecretKey;
import java.util.Date;

@Service
@RequiredArgsConstructor
@Slf4j
public class AuthServiceImpl implements AuthService {

    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final AuditLogService auditLogService;
    private final HttpServletRequest httpRequest;
    private final LoginAttemptService loginAttemptService;

    @Value("${app.jwt.secret}")
    private String jwtSecret;

    @Value("${app.jwt.expiration-ms:86400000}")
    private long jwtExpirationMs;

    /** Used to spend the same hashing time when the email does not exist (prevents timing-based user enumeration). */
    private String dummyHash;

    @PostConstruct
    void initDummyHash() {
        this.dummyHash = passwordEncoder.encode("dummy-password-for-timing");
    }

    @Override
    public LoginResponseDTO login(LoginDTO loginDTO) {
        final String email = loginDTO.getEmail() == null ? "" : loginDTO.getEmail().trim();
        final String ip = getClientIp();
        final String userAgent = httpRequest.getHeader("User-Agent");

        // 1. Locked? Reject before hitting the DB or checking the password.
        long wait = loginAttemptService.secondsRemaining(email);
        if (wait > 0) {
            log.warn("Login blocked (locked) for email: {}", email);
            throw new IntranetException(lockedMessage(wait), HttpStatus.TOO_MANY_REQUESTS);
        }

        try {
            User user = userRepository.findByEmail(email).orElse(null);

            // 2. Unknown email or wrong password: handled identically.
            String rawPassword = loginDTO.getPassword() == null ? "" : loginDTO.getPassword();
            boolean passwordOk;
            if (user != null) {
                passwordOk = passwordEncoder.matches(rawPassword, user.getPassword());
            } else {
                passwordEncoder.matches(rawPassword, dummyHash); // burn the same time as a real check
                passwordOk = false;
            }

            if (!passwordOk) {
                boolean justLocked = loginAttemptService.recordFailure(email);
                log.warn("Failed login attempt for email: {}", email);

                auditLogService.record(
                        user != null ? user.getUsername() : email,
                        user != null ? user.getName() : null,
                        AuditLog.EventType.LOGIN_FAILED,
                        AuditLog.EventStatus.FAILURE,
                        ip, userAgent,
                        justLocked ? "Invalid credentials - temporarily locked" : "Invalid credentials"
                );

                if (justLocked) {
                    throw new IntranetException(
                            lockedMessage(loginAttemptService.secondsRemaining(email)),
                            HttpStatus.TOO_MANY_REQUESTS);
                }
                throw new IntranetException("Invalid email or password", HttpStatus.UNAUTHORIZED);
            }

            // 3. Correct password but disabled account (not counted as a brute-force failure).
            if (!user.getActive()) {
                log.warn("Inactive user attempted login: {}", email);

                auditLogService.record(
                        user.getUsername(),
                        user.getName(),
                        AuditLog.EventType.LOGIN_FAILED,
                        AuditLog.EventStatus.FAILURE,
                        ip, userAgent,
                        "Account disabled"
                );

                throw new IntranetException(
                        "Your account has been disabled. Please contact an administrator.",
                        HttpStatus.UNAUTHORIZED);
            }

            // 4. Success
            loginAttemptService.recordSuccess(email);
            String token = generateToken(user);

            auditLogService.record(
                    user.getUsername(),
                    user.getName(),
                    AuditLog.EventType.LOGIN,
                    AuditLog.EventStatus.SUCCESS,
                    ip, userAgent,
                    null
            );

            log.info("User logged in successfully: {}", user.getEmail());

            return new LoginResponseDTO(
                    token,
                    user.getId(),
                    user.getName(),
                    user.getEmail(),
                    user.getUsername(),
                    user.getRole().name(),
                    user.getSegment(),
                    user.getDepartment()
            );

        } catch (IntranetException e) {
            throw e; // already audited at the point it was thrown
        } catch (Exception e) {
            log.error("Unexpected error during login for email: {}", email, e);
            throw new IntranetException("Login failed. Please try again.", HttpStatus.INTERNAL_SERVER_ERROR);
        }
    }

    private String lockedMessage(long seconds) {
        return "Too many failed attempts. Please try again in " + seconds + " seconds.";
    }

    private String generateToken(User user) {
        try {
            SecretKey key = Keys.hmacShaKeyFor(jwtSecret.getBytes());
            return Jwts.builder()
                    .subject(String.valueOf(user.getId()))
                    .claim("email", user.getEmail())
                    .claim("name", user.getName())
                    .claim("username", user.getUsername())
                    .claim("role", user.getRole().name())
                    .claim("location", user.getSegment())
                    .claim("department", user.getDepartment())
                    .issuedAt(new Date())
                    .expiration(new Date(System.currentTimeMillis() + jwtExpirationMs))
                    .signWith(key)
                    .compact();
        } catch (Exception e) {
            log.error("Failed to generate JWT token for user: {}", user.getEmail(), e);
            throw new IntranetException("Failed to generate authentication token", HttpStatus.INTERNAL_SERVER_ERROR);
        }
    }

    private String getClientIp() {
        String ip = httpRequest.getHeader("X-Forwarded-For");
        if (ip != null && !ip.isBlank()) return ip.split(",")[0].trim();
        ip = httpRequest.getHeader("X-Real-IP");
        if (ip != null && !ip.isBlank()) return ip;
        return httpRequest.getRemoteAddr();
    }
}