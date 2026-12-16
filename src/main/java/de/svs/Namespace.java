package de.svs;

import com.mongodb.client.MongoCollection;
import com.mongodb.client.model.FindOneAndUpdateOptions;
import com.mongodb.client.model.ReturnDocument;
import io.quarkus.mongodb.panache.PanacheMongoEntityBase;
import io.quarkus.mongodb.panache.common.MongoEntity;
import org.bson.codecs.pojo.annotations.BsonId;
import org.bson.types.ObjectId;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import static com.mongodb.client.model.Filters.eq;
import static com.mongodb.client.model.Updates.max;
import static com.mongodb.client.model.Updates.setOnInsert;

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
        Instant expiry = activatedUntil.truncatedTo(ChronoUnit.MILLIS);
        MongoCollection<Namespace> namespaces = mongoCollection();
        // A unique index on name prevents two simultaneous upserts from inserting duplicates.
        Namespace existing = namespaces.findOneAndUpdate(
                eq("name", name),
                setOnInsert("activatedUntil", expiry),
                new FindOneAndUpdateOptions().upsert(true));
        return existing == null ? new Activation(expiry, true) : new Activation(existing.activatedUntil, false);
    }

    public record Activation(Instant activatedUntil, boolean created) {}

    public static Optional<Namespace> extendActivation(String name, Instant activatedUntil) {
        MongoCollection<Namespace> namespaces = mongoCollection();
        return Optional.ofNullable(namespaces.findOneAndUpdate(
                eq("name", name),
                max("activatedUntil", activatedUntil),
                new FindOneAndUpdateOptions().returnDocument(ReturnDocument.AFTER)));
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
