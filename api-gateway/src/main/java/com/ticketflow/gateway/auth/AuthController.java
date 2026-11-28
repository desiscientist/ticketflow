package com.ticketflow.gateway.auth;

import com.ticketflow.common.web.ApiException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.List;

/**
 * POST /auth/register and /auth/login.
 *
 * <p>BCrypt is deliberately slow (~50-100 ms) to make password cracking expensive. On a
 * reactive server that work must NOT run on the event-loop threads (there are only a few),
 * so it is moved to the boundedElastic scheduler.
 */
@RestController
@RequestMapping("/auth")
public class AuthController {

    private final UserStore userStore;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;

    public AuthController(UserStore userStore, PasswordEncoder passwordEncoder, JwtService jwtService) {
        this.userStore = userStore;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
    }

    @PostMapping("/register")
    @ResponseStatus(HttpStatus.CREATED)
    public Mono<JwtService.Token> register(@Valid @RequestBody Credentials body) {
        return Mono.fromCallable(() -> passwordEncoder.encode(body.password()))
                .subscribeOn(Schedulers.boundedElastic())
                .flatMap(hash -> userStore.createIfAbsent(body.username(), hash, List.of("USER")))
                .flatMap(created -> created
                        ? Mono.just(jwtService.issue(body.username().toLowerCase(), List.of("USER")))
                        : Mono.error(ApiException.conflict("USERNAME_TAKEN", "Username is already taken")));
    }

    @PostMapping("/login")
    public Mono<JwtService.Token> login(@Valid @RequestBody Credentials body) {
        // Same error for "no such user" and "wrong password": don't reveal which usernames exist.
        ApiException invalid = new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_CREDENTIALS", "Invalid username or password");
        return userStore.find(body.username())
                .switchIfEmpty(Mono.error(invalid))
                .flatMap(user -> Mono.fromCallable(() -> passwordEncoder.matches(body.password(), user.passwordHash()))
                        .subscribeOn(Schedulers.boundedElastic())
                        .flatMap(ok -> ok ? Mono.just(jwtService.issue(user.username(), user.roles())) : Mono.error(invalid)));
    }

    public record Credentials(
            @NotBlank @Pattern(regexp = "[a-zA-Z0-9_.-]{3,32}", message = "3-32 letters, digits, '.', '_' or '-'") String username,
            @NotBlank @Size(min = 8, max = 72, message = "must be 8-72 characters") String password) {
    }
}
