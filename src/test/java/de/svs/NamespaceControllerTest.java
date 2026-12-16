package de.svs;

import de.svs.status.NamespaceStatus;
import io.quarkus.test.common.WithTestResource;
import io.quarkus.test.junit.QuarkusMock;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import io.smallrye.mutiny.Multi;
import io.smallrye.mutiny.helpers.test.AssertSubscriber;
import jakarta.inject.Inject;
import jakarta.ws.rs.sse.OutboundSseEvent;
import org.bson.Document;
import org.jboss.resteasy.reactive.RestMulti;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import jakarta.ws.rs.NotFoundException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static io.restassured.RestAssured.given;
import static java.time.temporal.ChronoUnit.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.when;

@QuarkusTest
@WithTestResource(QuarkusMongoDbTestResource.ContainerResource.class)
class NamespaceControllerTest {

    @Inject
    NamespaceController namespaceController;

    @Inject
    NamespaceIndexes namespaceIndexes;

    @BeforeAll
    public static void setup() {
        NamespaceActivationWaiter mock = Mockito.mock(NamespaceActivationWaiter.class);
        String namespace = any(String.class);
        when(mock.waitForNamespaceToBecomeAvailable(namespace, anyInt())).thenReturn(Multi.createFrom().empty());
        QuarkusMock.installMockForType(mock, NamespaceActivationWaiter.class);
    }

    @Test
    void readinessRejectsInvalidNamespaceNames() {
        given().get("/namespace/invalid.example/readiness").then().statusCode(400);
    }

    @Test
    void readinessReturns503UntilTheNamespaceIsReady() {
        String namespace = "svsdev-701";
        NamespaceStatus status = Mockito.mock(NamespaceStatus.class);
        when(status.readiness(namespace)).thenReturn(
                CompletableFuture.completedFuture(new NamespaceStatus.Readiness(false, "Starting")),
                CompletableFuture.completedFuture(new NamespaceStatus.Readiness(true, "Ready")));
        QuarkusMock.installMockForType(status, NamespaceStatus.class);

        given().get("/namespace/{namespace}/readiness", namespace).then().statusCode(503);
        given().get("/namespace/{namespace}/readiness", namespace).then().statusCode(200);
    }

    @Test
    void startupCreatesTheUniqueNameIndexAndTheOperationCanBeRepeated() {
        assertThat(Namespace.mongoCollection().listIndexes())
                .anySatisfy(index -> {
                    assertThat(index.getString("name")).isEqualTo("name_1");
                    assertThat(index.get("key")).isEqualTo(new Document("name", 1));
                    assertThat(index.getBoolean("unique")).isTrue();
                });
        namespaceIndexes.ensureUniqueNameIndex();
    }

    @Test
    void createsActivationOnceAndReturnsTheSameExpiry() {
        String namespace = UUID.randomUUID().toString();
        String expiry = given().contentType(ContentType.JSON).body(Map.of("name", namespace))
                .post("/namespace/createIfNotExists").then().statusCode(201)
                .extract().path("activatedUntil");

        assertThat(Instant.parse(expiry)).isCloseTo(Instant.now().plus(2, DAYS), within(2, SECONDS));

        String repeatedExpiry = given().contentType(ContentType.JSON).body(Map.of("name", namespace))
                .post("/namespace/createIfNotExists").then().statusCode(200)
                .extract().path("activatedUntil");
        assertThat(repeatedExpiry).isEqualTo(expiry);
    }

    @Test
    void keepsExpiredRecordWithGeneratedId() {
        String namespace = UUID.randomUUID().toString();
        Namespace existing = Namespace.create(namespace, Instant.EPOCH);
        existing.persist();

        int active = given().contentType(ContentType.JSON).body(Map.of("name", namespace))
                .post("/namespace/createIfNotExists").then().statusCode(200)
                .extract().path("active");

        assertThat(active).isZero();
        assertThat(Namespace.findByName(namespace)).contains(existing);
        assertThat(Namespace.findByName(namespace).orElseThrow().activatedUntil).isEqualTo(Instant.EPOCH);
    }

    @Test
    void concurrentRequestsCreateOneRecord() throws Exception {
        String namespace = UUID.randomUUID().toString();
        CyclicBarrier start = new CyclicBarrier(2);
        Callable<Integer> activate = () -> {
            start.await(5, TimeUnit.SECONDS);
            return given().contentType(ContentType.JSON).body(Map.of("name", namespace))
                    .post("/namespace/createIfNotExists").statusCode();
        };
        try (var executor = Executors.newFixedThreadPool(2)) {
            var requests = executor.invokeAll(List.of(activate, activate), 15, TimeUnit.SECONDS);
            assertThat(List.of(requests.get(0).get(), requests.get(1).get()))
                    .containsExactlyInAnyOrder(200, 201);
        }
    }

    @Test
    void createIfNotExistsAndWaitExistingNamespace() {
        String namespaceName = UUID.randomUUID().toString();
        Namespace namespace = new Namespace();
        namespace.name = namespaceName;
        namespace.activatedUntil = Instant.EPOCH;
        namespace.persist();

        RestMulti<OutboundSseEvent> multi = namespaceController.createIfNotExistsAndWait(namespaceDto(namespaceName));
        AssertSubscriber<OutboundSseEvent> subscriber = multi.subscribe().withSubscriber(AssertSubscriber.create(0));

        Optional<Namespace> nsByName = Namespace.findByName(namespaceName);
        assertThat(nsByName).isPresent();
        assertThat(nsByName.get().name).isEqualTo(namespaceName);
        assertThat(nsByName.get().activatedUntil).isEqualTo(Instant.EPOCH);
        assertThat(multi.getStatus()).isEqualTo(304);
        subscriber.assertCompleted().awaitItems(0).assertItems();
    }

    private static NamespaceDto namespaceDto(String namespaceName) {
        NamespaceDto dto = new NamespaceDto();
        dto.setName(namespaceName);
        return dto;
    }

    @Test
    void createIfNotExistsAndWaitNewNamespace() {
        String namespaceName = UUID.randomUUID().toString();
        RestMulti<OutboundSseEvent> multi = namespaceController.createIfNotExistsAndWait(namespaceDto(namespaceName));
        AssertSubscriber<OutboundSseEvent> subscriber = multi.subscribe().withSubscriber(AssertSubscriber.create(0));

        Optional<Namespace> nsByName = Namespace.findByName(namespaceName);
        assertThat(nsByName).isPresent();
        assertThat(nsByName.get().name).isEqualTo(namespaceName);
        assertThat(nsByName.get().activatedUntil).isCloseTo(Instant.now().plus(2, DAYS), within(1, SECONDS));
        assertThat(multi.getStatus()).isEqualTo(201);
        subscriber.assertCompleted().awaitItems(0).assertItems();
    }

    @Test
    void extendReturnsTheUpdatedExpiryForAnExistingNamespace() {
        String namespace = UUID.randomUUID().toString();
        Namespace.create(namespace, Instant.EPOCH).persist();

        String expiry = given().contentType(ContentType.JSON).body(Map.of("name", namespace))
                .post("/namespace/extend").then().statusCode(200).extract().path("activatedUntil");

        Instant activatedUntil = Instant.parse(expiry);
        assertThat(activatedUntil).isCloseTo(Instant.now().plus(2, DAYS), within(2, SECONDS));
        assertThat(Namespace.findByName(namespace).orElseThrow().activatedUntil).isEqualTo(activatedUntil);
    }

    @Test
    void extendReturns404ForAMissingNamespace() {
        String namespace = UUID.randomUUID().toString();

        given().contentType(ContentType.JSON).body(Map.of("name", namespace))
                .post("/namespace/extend").then().statusCode(404);
        assertThat(Namespace.findByName(namespace)).isEmpty();
    }

    @Test
    void extendAndWaitNamespaceNotFound() {
        String namespaceName = UUID.randomUUID().toString();

        RestMulti<OutboundSseEvent> multi = namespaceController.extendAndWait(namespaceDto(namespaceName));
        AssertSubscriber<OutboundSseEvent> subscriber = multi.subscribe().withSubscriber(AssertSubscriber.create(0));

        Optional<Namespace> nsByName = Namespace.findByName(namespaceName);
        assertThat(nsByName).isEmpty();
        assertThat(multi.getStatus()).isEqualTo(404);
        subscriber.assertCompleted().awaitItems(0).assertItems();
    }


    @Test
    void extendAndWait() {
        String namespaceName = UUID.randomUUID().toString();
        Namespace namespace = new Namespace();
        namespace.name = namespaceName;
        namespace.activatedUntil = Instant.EPOCH;
        namespace.persist();

        RestMulti<OutboundSseEvent> multi = namespaceController.extendAndWait(namespaceDto(namespaceName));
        AssertSubscriber<OutboundSseEvent> subscriber = multi.subscribe().withSubscriber(AssertSubscriber.create(0));

        Optional<Namespace> nsByName = Namespace.findByName(namespaceName);
        assertThat(nsByName).isPresent();
        assertThat(nsByName.get().name).isEqualTo(namespaceName);
        assertThat(nsByName.get().activatedUntil).isCloseTo(Instant.now().plus(2, DAYS), within(1, SECONDS));
        assertThat(multi.getStatus()).isEqualTo(200);
        subscriber.assertCompleted().awaitItems(0).assertItems();
    }


    @Test
    void extendAndWaitWithLaterActivatedUntilAlreadySet() {
        String namespaceName = UUID.randomUUID().toString();
        Instant activatedUntil = Instant.now().plus(666, DAYS);
        Namespace namespace = new Namespace();
        namespace.name = namespaceName;
        namespace.activatedUntil = activatedUntil;
        namespace.persist();

        RestMulti<OutboundSseEvent> multi = namespaceController.extendAndWait(namespaceDto(namespaceName));
        AssertSubscriber<OutboundSseEvent> subscriber = multi.subscribe().withSubscriber(AssertSubscriber.create(0));

        Optional<Namespace> nsByName = Namespace.findByName(namespaceName);
        assertThat(nsByName).isPresent();
        assertThat(nsByName.get().name).isEqualTo(namespaceName);
        // nanos are lost in mongodb
        assertThat(nsByName.get().activatedUntil).isCloseTo(activatedUntil, within(1, MILLIS));
        assertThat(multi.getStatus()).isEqualTo(200);
        subscriber.assertCompleted().awaitItems(0).assertItems();
    }

    @Test
    void isNamespaceActiveReturnsActiveForFutureActivatedUntil() {
        String namespaceName = UUID.randomUUID().toString();
        Instant activatedUntil = Instant.now().plus(1, DAYS);
        Namespace namespace = new Namespace();
        namespace.name = namespaceName;
        namespace.activatedUntil = activatedUntil;
        namespace.persist();

        NamespaceController.NamespaceActiveResponse response = namespaceController.isNamespaceActive(namespaceName);

        assertThat(response.name()).isEqualTo(namespaceName);
        assertThat(response.activatedUntil()).isCloseTo(activatedUntil, within(1, MILLIS));
        assertThat(response.active()).isEqualTo(1);
        assertThat(response.inactive()).isEqualTo(0);
    }

    @Test
    void isNamespaceActiveReturnsInactiveForPastActivatedUntil() {
        String namespaceName = UUID.randomUUID().toString();
        Instant activatedUntil = Instant.now().minus(1, DAYS);
        Namespace namespace = new Namespace();
        namespace.name = namespaceName;
        namespace.activatedUntil = activatedUntil;
        namespace.persist();

        NamespaceController.NamespaceActiveResponse response = namespaceController.isNamespaceActive(namespaceName);

        assertThat(response.name()).isEqualTo(namespaceName);
        assertThat(response.activatedUntil()).isCloseTo(activatedUntil, within(1, MILLIS));
        assertThat(response.active()).isEqualTo(0);
        assertThat(response.inactive()).isEqualTo(1);
    }

    @Test
    void isNamespaceActiveThrowsNotFoundForUnknownNamespace() {
        String namespaceName = UUID.randomUUID().toString();

        assertThatThrownBy(() -> namespaceController.isNamespaceActive(namespaceName))
                .isInstanceOf(NotFoundException.class)
                .hasMessageContaining(namespaceName);
    }
}
