package de.svs;

import de.svs.status.NamespaceStatus;
import io.quarkus.qute.CheckedTemplate;
import io.quarkus.qute.TemplateInstance;
import io.smallrye.common.annotation.Blocking;
import io.smallrye.mutiny.Multi;
import jakarta.inject.Inject;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.sse.OutboundSseEvent;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;
import org.jboss.resteasy.reactive.RestMulti;
import org.jboss.resteasy.reactive.RestResponse;
import org.jboss.resteasy.reactive.RestStreamElementType;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.concurrent.CompletionStage;

@Path("/namespace")
public class NamespaceController {

    private static final Logger logger = Logger.getLogger(NamespaceController.class);

    @ConfigProperty(name = "namespace.activationHours", defaultValue = "48")
    int activationHours;

    @ConfigProperty(name = "externalHostName", defaultValue = "localhost")
    String externalHostName;

    @Inject
    NamespaceActivationWaiter namespaceActivationWaiter;

    @Inject
    NamespaceStatus namespaceStatus;

    @CheckedTemplate
    public static class Templates {
        public static native TemplateInstance namespace(String host, String defaultNamespace, String message, boolean pollNamespace);
    }

    private Instant getActivatedUntil() {
        return Instant.now().plus(activationHours, ChronoUnit.HOURS);
    }


    @GET
    @Produces(MediaType.TEXT_HTML)
    public TemplateInstance get(@QueryParam("namespace") Optional<String> namespace, @QueryParam("redirected-from-503") Optional<Boolean> gotRedirectedFrom503) {
        return Templates.namespace(this.externalHostName,
                namespace.orElse(""),
                gotRedirectedFrom503.filter(Boolean::booleanValue)
                        .map(b -> "You got here because your namespace appears to be deactivated")
                        .orElse(null),
                false);
    }

    @POST
    @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
    @Produces(MediaType.TEXT_HTML)
    public TemplateInstance post(@FormParam("namespace") String namespace, @FormParam("action") Action action) {
        logger.info("post called " + namespace + " " + action);

        final Instant activatedUntil = switch (action) {
            case ACTIVATE -> getActivatedUntil();
        };

        Optional<Namespace> nsOp = Namespace.extendActivation(namespace, activatedUntil);
        final boolean pollNamespace;
        final String message;
        if (nsOp.isPresent()) {
            message = "namespace " + namespace + " is now activated until " + activatedUntil;
            pollNamespace = true;
        } else {
            message = namespace + " not found";
            pollNamespace = false;
        }
        logger.info(message);
        return Templates.namespace(this.externalHostName, namespace, message, pollNamespace);
    }

    @POST
    @Path("/createIfNotExists")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    @Blocking
    public Response createIfNotExists(NamespaceDto dto) {
        String namespace = validatedNamespace(dto);
        Namespace.Activation activation = Namespace.createIfAbsent(namespace, getActivatedUntil());
        return Response.status(activation.created() ? Response.Status.CREATED : Response.Status.OK)
                .entity(activeResponse(namespace, activation.activatedUntil()))
                .build();
    }

    @POST
    @Path("/extend")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    @Blocking
    public NamespaceActiveResponse extend(NamespaceDto dto) {
        String namespace = validatedNamespace(dto);
        return Namespace.extendActivation(namespace, getActivatedUntil())
                .map(record -> activeResponse(record.name, record.activatedUntil))
                .orElseThrow(() -> new NotFoundException("Namespace " + namespace + " not found"));
    }

    private static String validatedNamespace(NamespaceDto dto) {
        if (dto == null) {
            throw new BadRequestException("Namespace request is required");
        }
        NamespaceStatus.validateNamespace(dto.getName());
        return dto.getName();
    }

    @POST
    @Path("/createIfNotExistsAndWait")
    @RestStreamElementType(MediaType.TEXT_PLAIN)
    public RestMulti<OutboundSseEvent> createIfNotExistsAndWait(NamespaceDto dto) {
        String namespace = dto.getName();
        NamespaceStatus.validateNamespace(namespace);
        Namespace.Activation activation = Namespace.createIfAbsent(namespace, getActivatedUntil());
        if (!activation.created()) {
            logger.info("attempted to create namespace " + namespace + " but already present, won't wait");
            return RestMulti.<OutboundSseEvent>fromMultiData(Multi.createFrom().empty())
                    .status(304)
                    .build();
        } else {
            logger.info("creating namespace " + namespace + ", will wait");
            return RestMulti.fromMultiData(namespaceActivationWaiter.waitForNamespaceToBecomeAvailable(namespace, dto.getMaxWaitTimeInSeconds()))
                    .status(201)
                    .build();
        }
    }

    @POST
    @Path("/extendAndWait")
    @RestStreamElementType(MediaType.TEXT_PLAIN)
    public RestMulti<OutboundSseEvent> extendAndWait(NamespaceDto dto) {
        String namespace = dto.getName();
        if (Namespace.extendActivation(namespace, getActivatedUntil()).isPresent()) {
            logger.info("extending activation time of " + namespace);
            return RestMulti.fromMultiData(namespaceActivationWaiter.waitForNamespaceToBecomeAvailable(namespace, dto.getMaxWaitTimeInSeconds()))
                    .status(200)
                    .build();
        } else {
            logger.info("namespace (" + namespace+ ") to extend activation time has not been not found");
            return RestMulti.<OutboundSseEvent>fromMultiData(Multi.createFrom().empty())
                    .status(404)
                    .build();
        }
    }

    @PUT
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public NamespaceDto createNamespaceEntry(NamespaceDto dto) {
        NamespaceStatus.validateNamespace(dto.getName());
        Namespace.Activation activation = Namespace.createIfAbsent(dto.getName(), getActivatedUntil());
        dto.setActivatedUntil(activation.activatedUntil());
        logger.info("namespace " + dto.getName() + " is active until " + dto.getActivatedUntil());
        return dto;
    }

    @Path("/status")
    @GET()
    @RestStreamElementType(MediaType.TEXT_PLAIN)
    public Multi<OutboundSseEvent> status(@QueryParam("namespace") String namespace) {
        return namespaceActivationWaiter.waitForNamespaceToBecomeAvailable(namespace, 60);
    }

    @GET
    @Path("/{namespace}/readiness")
    @Produces(MediaType.TEXT_PLAIN)
    public CompletionStage<RestResponse<String>> readiness(@PathParam("namespace") String namespace) {
        return namespaceStatus.readiness(namespace).thenApply(result -> RestResponse.status(
                result.ready() ? Response.Status.OK : Response.Status.SERVICE_UNAVAILABLE, result.message()));
    }

    @Path("/{namespace}/active")
    @GET
    @Produces(MediaType.APPLICATION_JSON)
    public NamespaceActiveResponse isNamespaceActive(@PathParam("namespace") String namespace) {
        return Namespace.findByName(namespace)
                .map(record -> activeResponse(record.name, record.activatedUntil))
                .orElseThrow(() -> new NotFoundException("Namespace " + namespace + " not found"));
    }

    private static NamespaceActiveResponse activeResponse(String name, Instant activatedUntil) {
        int active = activatedUntil.isAfter(Instant.now()) ? 1 : 0;
        return new NamespaceActiveResponse(name, activatedUntil, active, 1 - active);
    }

    /**
     * @param active   1 if namespace is active, 0 otherwise.
     * @param inactive inverse of active (1 if inactive, 0 if active).
     *                 Both must be int (not boolean) because KEDA's metrics-api scaler only accepts numeric values.
     */
    public record NamespaceActiveResponse(String name, Instant activatedUntil, int active, int inactive) {}

}
