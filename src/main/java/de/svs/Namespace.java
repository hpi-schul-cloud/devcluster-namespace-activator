package de.svs;

import com.mongodb.ErrorCategory;
import com.mongodb.MongoWriteException;
import io.quarkus.mongodb.panache.PanacheMongoEntityBase;
import io.quarkus.mongodb.panache.common.MongoEntity;
import org.bson.codecs.pojo.annotations.BsonId;
import org.bson.types.ObjectId;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

@MongoEntity(collection = "namespaces")
public class Namespace extends PanacheMongoEntityBase {
    @BsonId
    public ObjectId id = new ObjectId();
    public String name;
    public Instant activatedUntil;

    public static Namespace create(String name, Instant activatedUntil) {
        Namespace namespace = new Namespace();
        namespace.name = name;
        namespace.activatedUntil = activatedUntil;
        return namespace;
    }

    public static Activation createIfAbsent(String name, Instant activatedUntil) {
        return findByName(name)
                .map(namespace -> new Activation(namespace, false))
                .orElseGet(() -> {
                    Namespace namespace = create(name, activatedUntil.truncatedTo(ChronoUnit.MILLIS));
                    namespace.id = activationId(name);
                    try {
                        namespace.persist();
                        return new Activation(namespace, true);
                    } catch (MongoWriteException e) {
                        if (e.getError().getCategory() != ErrorCategory.DUPLICATE_KEY) {
                            throw e;
                        }
                        return findByName(name)
                                .map(existing -> new Activation(existing, false))
                                .orElseThrow(() -> e);
                    }
                });
    }

    private static ObjectId activationId(String name) {
        // MongoDB's existing unique _id index serializes concurrent creates for the same name.
        // Look up existing records by name first because they may have generated ObjectIds.
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return new ObjectId(Arrays.copyOf(digest.digest(name.getBytes(StandardCharsets.UTF_8)), 12));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required to create namespace activation IDs", e);
        }
    }

    public record Activation(Namespace namespace, boolean created) {}

    public void updateActivatedUntilIfLater(Instant activatedUntil) {
        this.activatedUntil = activatedUntil.isAfter(this.activatedUntil) ? activatedUntil : this.activatedUntil;
    }

    public static Optional<Namespace> findByName(String name) {
        return find("name", name).singleResultOptional();
    }

    public static List<Namespace> findByActivatedUntilOlderThan(Instant activatedUntil) {
        return find("activatedUntil < ?1", activatedUntil).list();
    }

    public static long countActiveNamespaces() {
        LocalDateTime now = LocalDateTime.now();
        return count("activatedUntil > ?1", now);
    }

    public static long countTotalNamespaces() {
        return count();
    }

    public static List<Namespace> getAll() {
        return findAll().list();
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        Namespace that = (Namespace) o;
        return Objects.equals(id, that.id);
    }

    @Override
    public int hashCode() {
        return Objects.hash(id);
    }
}
