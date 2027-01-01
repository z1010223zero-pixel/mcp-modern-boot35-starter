package io.github.mcpmodern.boot35;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.context.SecurityContextImpl;

import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static io.github.mcpmodern.boot35.McpModernSecurityContextSupport.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

class McpModernSecurityContextAndErrorMapperEdgeTest {

    private static final String INTERNAL = "TOOL_ERROR: internal execution failure";
    private static final String PRIVATE = "java.sql.SQLException: SELECT password FROM users at /srv/db.sql"
        + "\n\tat privatepkg.Store.query(Store.java:42)";
    private final DefaultMcpToolErrorMapper mapper = new DefaultMcpToolErrorMapper();

    @AfterEach
    void clearCaller() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void nestedTransportFailureRestoresOuterContextThenClearsReusedWorker() throws Exception {
        var inner = UsernamePasswordAuthenticationToken.authenticated("inner", null, List.of());
        SecurityContextHolder.getContext().setAuthentication(inner);
        var transport = extractTransportContext();
        var outer = UsernamePasswordAuthenticationToken.authenticated("outer", null, List.of());
        SecurityContextHolder.getContext().setAuthentication(outer);
        var captured = captureCurrentSecurityContext();
        var worker = Executors.newSingleThreadExecutor();
        try {
            Thread thread = worker.submit(Thread::currentThread).get(5, TimeUnit.SECONDS);
            var failure = new AccessDeniedException(PRIVATE);
            var task = worker.submit(() -> runWithCapturedSecurityContextAndClear(captured, () -> {
                assertThat(Thread.currentThread()).isSameAs(thread);
                var context = SecurityContextHolder.getContext();
                assertThat(context.getAuthentication()).isSameAs(outer);
                try {
                    return runWithTransportSecurityContext(transport, () -> {
                        assertThat(SecurityContextHolder.getContext().getAuthentication()).isSameAs(inner);
                        assertThat(inner.getAuthorities()).isEmpty();
                        throw failure;
                    });
                } finally {
                    assertThat(SecurityContextHolder.getContext()).isSameAs(context);
                    assertThat(context.getAuthentication()).isSameAs(outer);
                }
            }));
            assertThatThrownBy(() -> task.get(5, TimeUnit.SECONDS))
                .isInstanceOf(ExecutionException.class).cause().isSameAs(failure);
            worker.submit(() -> {
                assertThat(Thread.currentThread()).isSameAs(thread);
                assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
            }).get(5, TimeUnit.SECONDS);
            assertThat(SecurityContextHolder.getContext().getAuthentication()).isSameAs(outer);
        } finally {
            worker.shutdownNow();
        }
    }

    @Test
    void failedSnapshotCannotLeaveStaleAuthenticationOnWorker() throws Exception {
        var failure = new IllegalStateException("unreadable snapshot");
        var broken = new SecurityContextImpl() {
            @Override
            public Authentication getAuthentication() {
                throw failure;
            }
        };
        var worker = Executors.newSingleThreadExecutor();
        try {
            Thread thread = worker.submit(() -> {
                SecurityContextHolder.getContext().setAuthentication(
                    UsernamePasswordAuthenticationToken.authenticated("stale", null, List.of()));
                assertThatThrownBy(() -> runWithCapturedSecurityContextAndClear(broken, () -> null))
                    .isSameAs(failure);
                return Thread.currentThread();
            }).get(5, TimeUnit.SECONDS);
            worker.submit(() -> {
                assertThat(Thread.currentThread()).isSameAs(thread);
                assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
            }).get(5, TimeUnit.SECONDS);
        } finally {
            worker.shutdownNow();
        }
    }

    @Test
    void nullAuthoritiesPreserveIdentityWithoutInventingGrants() throws Exception {
        var auth = new UsernamePasswordAuthenticationToken("user", null, List.of()) {
            @Override
            public Collection<GrantedAuthority> getAuthorities() {
                return null;
            }
        };
        SecurityContextHolder.getContext().setAuthentication(auth);
        var transport = extractTransportContext();
        SecurityContextHolder.clearContext();
        assertThat(transport.get(PRINCIPAL_KEY)).isEqualTo("user");
        runWithTransportSecurityContext(transport, () -> {
            var installed = SecurityContextHolder.getContext().getAuthentication();
            assertThat(installed).isSameAs(auth);
            assertThat(installed.getAuthorities()).isNull();
            return null;
        });
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
    }

    @Test
    void deepDenialOverridesBusinessMessageWhileAuthenticationFailureIsSanitized() {
        var denied = new AccessDeniedException(PRIVATE);
        assertThat(mapper.mapError(new McpPublicBusinessException("closed", deep(denied))))
            .isEqualTo("ACCESS_DENIED");
        assertThat(mapper.mapError(deep(new BadCredentialsException(PRIVATE)))).isEqualTo(INTERNAL);
        assertThat(mapper.mapError(deep(new McpPublicBusinessException("closed"))))
            .isEqualTo("BUSINESS_ERROR: closed");
    }

    @Test
    void cyclicCausesTerminateAndKeepOnlyExplicitlyPublicText() {
        var first = new IllegalStateException(PRIVATE);
        var second = new RuntimeException(PRIVATE, first);
        first.initCause(second);
        assertTimeoutPreemptively(Duration.ofSeconds(2), () -> {
            assertThat(mapper.mapError(deep(first))).isEqualTo(INTERNAL);
            assertThat(mapper.mapError(new McpPublicBusinessException("closed", second)))
                .isEqualTo("BUSINESS_ERROR: closed");
        });
    }

    @Test
    void missingPublicMessageNeverFallsBackToPrivateCause() {
        for (String message : new String[] {null, "", " \t\n"}) {
            assertThat(mapper.mapError(new McpPublicBusinessException(message, new Exception(PRIVATE))))
                .isEqualTo("BUSINESS_ERROR: business rule rejected");
        }
    }

    @Test
    void oversizedExplicitlyPublicMessageIsPreservedWithoutCauseDetails() {
        String message = "public ".repeat(10_000);
        assertThat(mapper.mapError(new McpPublicBusinessException(message, new Exception(PRIVATE))))
            .isEqualTo("BUSINESS_ERROR: " + message);
    }

    @Test
    void errorsAndExceptionsExposeNoDiagnostics() {
        for (Throwable failure : List.of(new AssertionError(PRIVATE), new Exception(PRIVATE))) {
            assertThat(mapper.mapError(failure)).isEqualTo(INTERNAL);
            assertThat(mapper.mapError(deep(failure))).isEqualTo(INTERNAL);
        }
    }

    private static Throwable deep(Throwable cause) {
        for (int i = 0; i < 32; i++) {
            cause = new CompletionException(PRIVATE, cause);
        }
        return cause;
    }
}
