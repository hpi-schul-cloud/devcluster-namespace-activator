package de.svs;

import com.mongodb.client.MongoCollection;
import com.mongodb.client.model.IndexOptions;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import org.bson.Document;

@ApplicationScoped
class NamespaceIndexes {
    void ensureUniqueNameIndex(@Observes StartupEvent event) {
        MongoCollection<Namespace> namespaces = Namespace.mongoCollection();
        Document nameKey = new Document("name", 1);
        for (Document index : namespaces.listIndexes()) {
            Document collation = index.get("collation", Document.class);
            if (nameKey.equals(index.get("key")) && Boolean.TRUE.equals(index.getBoolean("unique"))
                    && !Boolean.TRUE.equals(index.getBoolean("sparse")) && !index.containsKey("partialFilterExpression")
                    && (collation == null || "simple".equals(collation.getString("locale")))) {
                return;
            }
        }

        namespaces.createIndex(nameKey, new IndexOptions().unique(true));
    }
}
