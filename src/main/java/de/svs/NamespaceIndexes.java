package de.svs;

import com.mongodb.client.model.IndexOptions;
import io.quarkus.runtime.Startup;
import jakarta.enterprise.context.ApplicationScoped;

import static com.mongodb.client.model.Indexes.ascending;

@ApplicationScoped
class NamespaceIndexes {
    @Startup
    void ensureUniqueNameIndex() {
        Namespace.mongoCollection().createIndex(ascending("name"), new IndexOptions().unique(true));
    }
}
