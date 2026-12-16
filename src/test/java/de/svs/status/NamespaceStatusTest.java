package de.svs.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.*;

class NamespaceStatusTest {
    private final HttpClient client = mock();
    private final NamespaceStatus status = new NamespaceStatus(new ObjectMapper(), ".example.test", () -> client);

    @Test
    void reportsReadyOnlyWhenVersionConfirmsAllServicesAreAvailable() {
        assertThat(readiness(200, "{\"services-unavailable\":false}").ready()).isTrue();
        verify(client).sendAsync(argThat(request ->
                request.uri().equals(URI.create("https://svsdev-701.example.test/version"))), any());
    }

    @Test
    void startupAndMalformedResponsesRemainPending() {
        assertThat(readiness(503, "{}").message()).contains("HTTP 503");
        assertThat(readiness(200, "{\"services-unavailable\":true}").ready()).isFalse();
        assertThat(readiness(200, "{}").ready()).isFalse();
        assertThat(readiness(200, "{\"services-unavailable\":\"false\"}").ready()).isFalse();
        assertThat(readiness(200, "<html>").ready()).isFalse();
    }

    @Test
    void connectionFailureRemainsPending() {
        when(client.sendAsync(any(), any())).thenReturn(CompletableFuture.failedFuture(new IOException()));
        assertThat(status.readiness("svsdev-701").toCompletableFuture().join().ready()).isFalse();
    }

    @Test
    void stalledRequestTimesOutAndIsCancelled() throws Exception {
        var stalledRequest = new CompletableFuture<HttpResponse<Object>>();
        when(client.sendAsync(any(), any())).thenReturn(stalledRequest);

        var readiness = status.readiness("svsdev-701").toCompletableFuture().get(7, TimeUnit.SECONDS);

        assertThat(readiness.ready()).isFalse();
        assertThat(stalledRequest).isCancelled();
    }

    @Test
    void opensAFreshConnectionAfterAMisdirectedRequest() {
        HttpClient freshClient = mock();
        var clients = List.of(client, freshClient).iterator();
        NamespaceStatus readinessStatus = new NamespaceStatus(new ObjectMapper(), ".example.test", clients::next);
        respond(client, 421, "");
        respond(freshClient, 200, "{\"services-unavailable\":false}");

        assertThat(readinessStatus.readiness("svsdev-701").toCompletableFuture().join().ready()).isFalse();
        verify(client).shutdown();
        assertThat(readinessStatus.readiness("svsdev-701").toCompletableFuture().join().ready()).isTrue();
    }

    private NamespaceStatus.Readiness readiness(int httpStatus, String body) {
        respond(client, httpStatus, body);
        return status.readiness("svsdev-701").toCompletableFuture().join();
    }

    private static void respond(HttpClient client, int httpStatus, String body) {
        HttpResponse<Object> response = mock();
        when(response.statusCode()).thenReturn(httpStatus);
        when(response.body()).thenReturn(body);
        when(client.sendAsync(any(), any())).thenReturn(CompletableFuture.completedFuture(response));
    }
}
