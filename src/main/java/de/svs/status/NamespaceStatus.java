package de.svs.status;


import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.BadRequestException;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;
import java.util.regex.Pattern;

@ApplicationScoped
public class NamespaceStatus {

    private static final Logger logger = Logger.getLogger(NamespaceStatus.class);
    private static final Pattern NAMESPACE_LABEL = Pattern.compile("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?");
    private final ObjectMapper objectMapper;
    private final String baseDomain;
    private final Supplier<HttpClient> readinessClients;
    private volatile HttpClient readinessClient;

    @Inject
    public NamespaceStatus(ObjectMapper objectMapper, @ConfigProperty(name = "baseDomain") String baseDomain) {
        this(objectMapper, baseDomain, () -> HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build());
    }

    NamespaceStatus(ObjectMapper objectMapper, String baseDomain, Supplier<HttpClient> readinessClients) {
        this.objectMapper = objectMapper;
        this.baseDomain = baseDomain;
        this.readinessClients = readinessClients;
        this.readinessClient = readinessClients.get();
    }

    public static void validateNamespace(String namespace) {
        if (namespace == null || !NAMESPACE_LABEL.matcher(namespace).matches()) {
            throw new BadRequestException("Invalid namespace");
        }
    }

    public CompletionStage<Readiness> readiness(String namespace) {
        validateNamespace(namespace);
        HttpRequest request = HttpRequest.newBuilder(URI.create(baseUri(namespace) + "/version")).build();
        HttpClient client = readinessClient;
        var probe = client.sendAsync(request, HttpResponse.BodyHandlers.ofString());
        return probe.copy().orTimeout(5, TimeUnit.SECONDS)
                .handle((response, failure) -> {
                    if (failure != null) {
                        probe.cancel(true);
                        logger.debugf(failure, "Readiness check failed for %s", namespace);
                        return new Readiness(false, "/version request failed or timed out");
                    }
                    if (response.statusCode() == 421) {
                        replaceReadinessClient(client);
                    }
                    return interpretReadiness(response);
                });
    }

    private synchronized void replaceReadinessClient(HttpClient client) {
        if (readinessClient == client) {
            // A 421 rejects this connection context. The next poll needs a fresh connection.
            readinessClient = readinessClients.get();
            client.shutdown();
        }
    }

    @PreDestroy
    void stopReadinessClient() {
        readinessClient.shutdownNow();
    }

    private Readiness interpretReadiness(HttpResponse<String> response) {
        if (response.statusCode() != 200) {
            return new Readiness(false, "/version returned HTTP " + response.statusCode());
        }
        try {
            JsonNode version = objectMapper.readTree(response.body());
            JsonNode unavailable = version == null ? null : version.get("services-unavailable");
            if (unavailable == null || !unavailable.isBoolean()) {
                return new Readiness(false, "/version response is missing a boolean services-unavailable field");
            }
            return unavailable.booleanValue()
                    ? new Readiness(false, "/version reports unavailable services")
                    : new Readiness(true, "Namespace is ready");
        } catch (JsonProcessingException e) {
            return new Readiness(false, "/version returned invalid JSON");
        }
    }

    private String baseUri(String namespace) {
        return "https://" + namespace + baseDomain;
    }

    public record Readiness(boolean ready, String message) {}

    public StatusDto get(String namespace) {
        validateNamespace(namespace);
        String versionAggregatorJson = "";
        String baseUri = baseUri(namespace);
        String uri = baseUri + "/version";
        logger.debug("doing something " + namespace);
        HttpRequest request = HttpRequest.newBuilder(URI.create(uri)).GET().build();
        try (HttpClient httpClient = HttpClient.newHttpClient()) {
            HttpResponse<String> response = httpClient.sendAsync(request, HttpResponse.BodyHandlers.ofString()).get(5, TimeUnit.SECONDS);
            logger.debug("got response for " + namespace);

            if (response.statusCode() >= 200 && 300 >= response.statusCode()) {
                versionAggregatorJson = response.body();
                boolean available = !objectMapper.readTree(versionAggregatorJson).get("services-unavailable").asBoolean();
                if (available) {
                    return new StatusDto("available!", baseUri, true, true);
                } else {
                    return new StatusDto("/version is available ...", baseUri, true, false);
                }
            } else {
                return new StatusDto("/version returned 404 ...", baseUri, true, false);
            }

        } catch (JsonProcessingException e) {
            logger.error(e);
            return new StatusDto("invalid json? " + versionAggregatorJson, baseUri, false, true);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (ExecutionException | TimeoutException e) {
            throw new RuntimeException(e);
        }
    }
}
