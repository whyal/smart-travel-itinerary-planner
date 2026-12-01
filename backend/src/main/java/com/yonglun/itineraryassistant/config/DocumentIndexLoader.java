package com.yonglun.itineraryassistant.config;

import com.yonglun.itineraryassistant.service.IngestionService;
import com.yonglun.itineraryassistant.service.IngestionService.IndexedDocument;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.Map;

@Component
@ConditionalOnProperty(name = "app.vectorstore.type", havingValue = "pgvector", matchIfMissing = true)
public class DocumentIndexLoader {

    private static final Logger log = LoggerFactory.getLogger(DocumentIndexLoader.class);

    private final JdbcTemplate jdbcTemplate;
    private final EmbeddingProperties embeddingProperties;
    private final IngestionService ingestionService;

    public DocumentIndexLoader(JdbcTemplate jdbcTemplate, EmbeddingProperties embeddingProperties, IngestionService ingestionService) {
        this.jdbcTemplate = jdbcTemplate;
        this.embeddingProperties = embeddingProperties;
        this.ingestionService = ingestionService;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void loadExistingDocuments() {
        String table = embeddingProperties.getEffectiveTableName();
        try {
            Map<String, IndexedDocument> documentsById = new HashMap<>();
            jdbcTemplate.query(
                    "SELECT CAST(id AS varchar), metadata->>'destination', metadata->>'source_filename', metadata->>'doc_id' FROM public." + table,
                    rs -> {
                        documentsById.put(rs.getString(1), new IndexedDocument(rs.getString(2), rs.getString(3), rs.getString(4)));
                    });
            ingestionService.restoreDocumentIndex(documentsById);
            log.info("Restored {} existing documents from vector table '{}'", documentsById.size(), table);
        } catch (Exception e) {
            log.warn("Could not read existing documents from vector table '{}': {}", table, e.getMessage());
        }
    }
}
