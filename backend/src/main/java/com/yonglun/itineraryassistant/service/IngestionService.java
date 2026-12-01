package com.yonglun.itineraryassistant.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yonglun.itineraryassistant.dto.TravelDocumentDto;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.reader.pdf.PagePdfDocumentReader;
import org.springframework.ai.reader.pdf.config.PdfDocumentReaderConfig;
import org.springframework.ai.transformer.splitter.TokenTextSplitter;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.IntStream;

@Service
public class IngestionService {

    private static final Logger log = LoggerFactory.getLogger(IngestionService.class);

    private static final int MAX_TOP_K = 20;

    private final VectorStore vectorStore;
    private final ObjectMapper objectMapper;

    // shortcut: per-instance index drives stale-chunk deletion, query the table instead if running several instances.
    private final Map<String, IndexedDocument> index = new ConcurrentHashMap<>();
    private final Map<String, Object> fileLocks = new ConcurrentHashMap<>();
    private final TokenTextSplitter splitter = TokenTextSplitter.builder().build();

    public record IndexedDocument(String destination, String sourceFilename, String docId) {}

    public IngestionService(VectorStore vectorStore, ObjectMapper objectMapper) {
        this.vectorStore = vectorStore;
        this.objectMapper = objectMapper;
    }

    public int ingestDocuments(List<TravelDocumentDto> items, String defaultDestination) {
        return ingestDocuments(items, defaultDestination, null);
    }

    private int ingestDocuments(List<TravelDocumentDto> items, String defaultDestination, String sourceFilename) {
        if (items == null || items.isEmpty()) {
            return 0;
        }

        List<Document> documents = new ArrayList<>();

        for (TravelDocumentDto item : items) {
            if (item == null) continue;
            String dest = hasText(item.destination()) ? item.destination().trim()
                    : (hasText(defaultDestination) ? defaultDestination.trim() : "General");
            documents.addAll(toDocuments(item, dest, sourceFilename));
        }

        return recordAndStore(documents);
    }

    public int ingestDestinationKnowledge(List<String> rawArticles, String destination) {
        return ingestArticles(rawArticles, destination, null);
    }

    private int ingestArticles(List<String> rawArticles, String destination, String sourceFilename) {
        if (rawArticles == null || rawArticles.isEmpty()) {
            return 0;
        }

        String dest = hasText(destination) ? sanitizeText(destination).trim() : "General";
        List<Document> docs = rawArticles.stream()
                .filter(Objects::nonNull)
                .map(this::sanitizeText)
                .filter(this::hasText)
                .map(String::trim)
                .flatMap(article -> chunk(article).stream())
                .map(content -> {
                    Map<String, Object> meta = new HashMap<>();
                    meta.put("destination", dest);
                    meta.put("type", "travel_guide");
                    putIfText(meta, "source_filename", sourceFilename);
                    return new Document(
                            // Per-file ids stop one file's re-upload from deleting text another file shares.
                            generateDeterministicId(dest, sourceFilename != null ? sourceFilename : "article", content),
                            "Destination: " + dest + "\n\n" + content,
                            meta);
                })
                .toList();

        return recordAndStore(docs);
    }

    public int ingestFile(MultipartFile file, String fallbackDestination) throws Exception {
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("File cannot be empty.");
        }

        String sourceFilename = sanitizeText(file.getOriginalFilename());
        synchronized (fileLocks.computeIfAbsent(String.valueOf(sourceFilename), key -> new Object())) {
            return parseAndStore(file, fallbackDestination, sourceFilename);
        }
    }

    private int parseAndStore(MultipartFile file, String fallbackDestination, String cleanFilename) throws Exception {
        String filename = file.getOriginalFilename() != null ? file.getOriginalFilename().toLowerCase() : "";
        String dest = hasText(fallbackDestination) ? sanitizeText(fallbackDestination).trim() : "General";

        if (filename.endsWith(".pdf") || "application/pdf".equalsIgnoreCase(file.getContentType())) {
            ByteArrayResource resource = new ByteArrayResource(file.getBytes(), file.getOriginalFilename());
            PagePdfDocumentReader reader = new PagePdfDocumentReader(resource, PdfDocumentReaderConfig.builder().build());
            List<Document> rawDocs = reader.get().stream()
                    .map(this::sanitizeDocument)
                    .filter(doc -> doc != null && hasText(doc.getText()))
                    .toList();
            List<Document> splitDocs = splitter.apply(rawDocs);

            List<Document> enrichedDocs = splitDocs.stream()
                    .map(this::sanitizeDocument)
                    .filter(doc -> doc != null && hasText(doc.getText()))
                    .map(doc -> {
                        Map<String, Object> meta = new HashMap<>(doc.getMetadata());
                        meta.put("destination", dest);
                        meta.put("type", "travel_guide");
                        if (cleanFilename != null) {
                            meta.put("source_filename", cleanFilename);
                        }
                        String trimmedText = doc.getText().trim();
                        String sourceHeader = cleanFilename != null ? "\nSource: " + cleanFilename : "";
                        String content = "Destination: " + dest + sourceHeader + "\n\n" + trimmedText;
                        String docId = generateDeterministicId(dest, cleanFilename, trimmedText);
                        return new Document(docId, content, meta);
                    })
                    .toList();

            return recordAndStore(enrichedDocs);
        }

        if (filename.endsWith(".json") || (file.getContentType() != null && file.getContentType().contains("json"))) {
            JsonNode root;
            try (InputStream is = file.getInputStream()) {
                root = objectMapper.readTree(is);
            } catch (JsonProcessingException e) {
                throw new IllegalArgumentException("Malformed JSON: " + e.getOriginalMessage());
            }

            if (root.isArray()) {
                if (!root.isEmpty() && root.get(0).isTextual()) {
                    List<String> articles = objectMapper.convertValue(root, new TypeReference<List<String>>() {});
                    return ingestArticles(articles, dest, cleanFilename);
                }
                List<TravelDocumentDto> items = objectMapper.convertValue(root, new TypeReference<List<TravelDocumentDto>>() {});
                return ingestDocuments(items, dest, cleanFilename);
            }

            if (root.isObject()) {
                String targetDest = root.hasNonNull("destination") ? root.get("destination").asText() : dest;
                if (root.has("documents")) {
                    List<TravelDocumentDto> items = objectMapper.convertValue(root.get("documents"), new TypeReference<List<TravelDocumentDto>>() {});
                    return ingestDocuments(items, targetDest, cleanFilename);
                }
                if (root.has("articles")) {
                    List<String> articles = objectMapper.convertValue(root.get("articles"), new TypeReference<List<String>>() {});
                    return ingestArticles(articles, targetDest, cleanFilename);
                }
                return ingestDocuments(List.of(objectMapper.convertValue(root, TravelDocumentDto.class)), targetDest, cleanFilename);
            }

            throw new IllegalArgumentException("Unsupported JSON structure for ingestion.");
        }

        if (!filename.endsWith(".txt") && !filename.endsWith(".md")) {
            throw new IllegalArgumentException("Unsupported file type. Use .pdf, .json, .txt or .md.");
        }

        String rawText = new String(file.getBytes(), StandardCharsets.UTF_8);
        String text = sanitizeText(rawText);
        return ingestArticles(splitParagraphs(text), dest, cleanFilename);
    }

    private List<String> splitParagraphs(String text) {
        List<String> paragraphs = new ArrayList<>();
        StringBuilder headings = new StringBuilder();
        for (String raw : text.split("(?m)^\\s*$\\n+")) {
            String paragraph = raw.trim();
            if (paragraph.isEmpty()) continue;
            if (isHeading(paragraph)) {
                headings.append(paragraph).append("\n\n");
            } else {
                paragraphs.add(headings + paragraph);
                headings.setLength(0);
            }
        }
        if (!headings.isEmpty()) paragraphs.add(headings.toString().trim());
        return paragraphs;
    }

    private boolean isHeading(String paragraph) {
        return !paragraph.contains("\n")
                && (paragraph.startsWith("#") || (paragraph.length() < 80 && !paragraph.matches(".*[.!?。！？]$")));
    }

    private List<String> chunk(String text) {
        List<String> chunks = splitter.split(new Document(text)).stream().map(Document::getText).toList();
        // The splitter drops very short text, which must still be stored.
        return chunks.isEmpty() ? List.of(text) : chunks;
    }

    public List<Document> similaritySearch(String query, int topK) {
        String cleanQuery = sanitizeText(query);
        return vectorStore.similaritySearch(
                SearchRequest.builder().query(cleanQuery != null ? cleanQuery : "").topK(Math.min(MAX_TOP_K, Math.max(1, topK))).build()
        );
    }

    public int getIngestedDocumentCount() {
        return index.size();
    }

    public Set<String> getIngestedDestinations() {
        return new TreeSet<>(getDestinationDocumentCounts().keySet());
    }

    public Map<String, Integer> getDestinationDocumentCounts() {
        Map<String, Integer> counts = new TreeMap<>();
        index.values().forEach(entry -> counts.merge(entry.destination(), 1, Integer::sum));
        return counts;
    }

    public void restoreDocumentIndex(Map<String, IndexedDocument> documentsById) {
        documentsById.forEach((id, entry) -> index.putIfAbsent(id, new IndexedDocument(
                hasText(entry.destination()) ? entry.destination().trim() : "General",
                entry.sourceFilename(),
                entry.docId())));
    }

    private List<Document> toDocuments(TravelDocumentDto item, String destination, String sourceFilename) {
        String dest = sanitizeText(destination);
        dest = hasText(dest) ? dest.trim() : "General";
        String content = (item.content() != null) ? sanitizeText(item.content()).trim() : "";
        String title = (item.title() != null) ? sanitizeText(item.title()).trim() : "";
        String sourceId = hasText(item.id()) ? sanitizeText(item.id()).trim() : null;
        // PgVectorStore ids are UUIDs, so readable ids like "kyoto-ryoanji" are hashed and kept in doc_id.
        String docId = sourceId != null
                ? UUID.nameUUIDFromBytes(sourceId.getBytes(StandardCharsets.UTF_8)).toString()
                : generateDeterministicId(dest, sourceFilename != null ? sourceFilename + "::" + title : title, content);

        Map<String, Object> metadata = new HashMap<>();
        metadata.put("destination", dest);
        metadata.put("doc_id", sourceId != null ? sourceId : docId);
        metadata.put("type", "travel_guide");

        putIfText(metadata, "title", sanitizeText(item.title()));
        putIfText(metadata, "category", sanitizeText(item.category()));
        putIfText(metadata, "district", sanitizeText(item.district()));
        putIfText(metadata, "best_time_to_visit", sanitizeText(item.bestTimeToVisit()));
        putIfText(metadata, "suggested_duration", sanitizeText(item.suggestedDuration()));

        if (item.tags() != null && !item.tags().isEmpty()) {
            List<String> cleanTags = item.tags().stream()
                    .filter(Objects::nonNull)
                    .map(this::sanitizeText)
                    .filter(this::hasText)
                    .toList();
            if (!cleanTags.isEmpty()) {
                metadata.put("tags", String.join(", ", cleanTags));
            }
        }
        if (item.metadata() != null && !item.metadata().isEmpty()) {
            Map<String, Object> custom = new HashMap<>(sanitizeMetadata(item.metadata()));
            // These keys decide which stored rows get deleted, so callers cannot set them.
            custom.keySet().removeAll(List.of("doc_id", "source_filename"));
            metadata.putAll(custom);
        }
        putIfText(metadata, "source_filename", sourceFilename);

        StringBuilder sb = new StringBuilder("Destination: ").append(dest).append("\n");
        appendField(sb, "Title: ", sanitizeText(item.title()));
        appendField(sb, "District: ", sanitizeText(item.district()));
        appendField(sb, "Category: ", sanitizeText(item.category()));
        appendField(sb, "Best Time to Visit: ", sanitizeText(item.bestTimeToVisit()));
        appendField(sb, "Suggested Duration: ", sanitizeText(item.suggestedDuration()));

        if (!hasText(content)) {
            return List.of(new Document(docId, sb.toString().trim(), metadata));
        }

        List<String> chunks = chunk(content);
        return IntStream.range(0, chunks.size())
                .mapToObj(i -> new Document(
                        i == 0 ? docId : UUID.nameUUIDFromBytes((docId + "#" + i).getBytes(StandardCharsets.UTF_8)).toString(),
                        sb + "\n" + chunks.get(i),
                        metadata))
                .toList();
    }

    private int recordAndStore(List<Document> docs) {
        if (docs == null || docs.isEmpty()) return 0;

        Map<String, Document> uniqueDocsMap = new LinkedHashMap<>();
        for (Document rawDoc : docs) {
            if (rawDoc == null) continue;
            Document doc = sanitizeDocument(rawDoc);
            if (doc != null && hasText(doc.getId()) && hasText(doc.getText())) {
                uniqueDocsMap.put(doc.getId(), doc);
            }
        }

        if (uniqueDocsMap.isEmpty()) return 0;
        List<Document> uniqueDocs = new ArrayList<>(uniqueDocsMap.values());

        vectorStore.add(uniqueDocs);

        Map<String, IndexedDocument> added = new HashMap<>();
        uniqueDocs.forEach(doc -> added.put(doc.getId(), toIndexEntry(doc)));
        deleteStale(added);
        index.putAll(added);

        Set<String> destinations = new TreeSet<>();
        added.values().forEach(entry -> destinations.add(entry.destination()));

        log.info("Successfully ingested {} unique documents into VectorStore for destinations: {}", uniqueDocs.size(), destinations);
        return uniqueDocs.size();
    }

    private IndexedDocument toIndexEntry(Document doc) {
        Object destMeta = doc.getMetadata().get("destination");
        String dest = (destMeta instanceof String d && hasText(d)) ? d.trim() : "General";
        return new IndexedDocument(dest,
                (String) doc.getMetadata().get("source_filename"),
                (String) doc.getMetadata().get("doc_id"));
    }

    // Runs after add, so a failed embedding call leaves the previous version in place.
    private void deleteStale(Map<String, IndexedDocument> added) {
        Set<String> docIds = new HashSet<>();
        Set<List<String>> sources = new HashSet<>();
        for (IndexedDocument entry : added.values()) {
            if (entry.docId() != null) docIds.add(entry.docId());
            if (entry.sourceFilename() != null) sources.add(List.of(entry.destination(), entry.sourceFilename()));
        }

        List<String> stale = index.entrySet().stream()
                .filter(e -> !added.containsKey(e.getKey()))
                .filter(e -> {
                    IndexedDocument old = e.getValue();
                    return (old.docId() != null && docIds.contains(old.docId()))
                            || (old.sourceFilename() != null && sources.contains(List.of(old.destination(), old.sourceFilename())));
                })
                .map(Map.Entry::getKey)
                .toList();

        if (stale.isEmpty()) return;
        vectorStore.delete(stale);
        stale.forEach(index::remove);
        log.info("Deleted {} outdated documents replaced by this ingestion", stale.size());
    }

    private Document sanitizeDocument(Document doc) {
        if (doc == null) {
            return null;
        }
        String cleanId = sanitizeText(doc.getId());
        String cleanText = sanitizeText(doc.getText());
        Map<String, Object> cleanMetadata = sanitizeMetadata(doc.getMetadata());
        return new Document(cleanId, cleanText, cleanMetadata);
    }

    private Map<String, Object> sanitizeMetadata(Map<String, Object> metadata) {
        if (metadata == null || metadata.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<String, Object> clean = new HashMap<>();
        for (Map.Entry<String, Object> entry : metadata.entrySet()) {
            if (entry.getKey() == null) continue;
            String cleanKey = sanitizeText(entry.getKey());
            if (!hasText(cleanKey)) continue;
            clean.put(cleanKey, sanitizeValue(entry.getValue()));
        }
        return clean;
    }

    private Object sanitizeValue(Object val) {
        if (val == null) {
            return null;
        }
        if (val instanceof String s) {
            return sanitizeText(s);
        } else if (val instanceof List<?> list) {
            return list.stream()
                    .map(this::sanitizeValue)
                    .toList();
        } else if (val instanceof Map<?, ?> map) {
            Map<String, Object> cleanSubMap = new HashMap<>();
            for (Map.Entry<?, ?> e : map.entrySet()) {
                if (e.getKey() == null) continue;
                String k = sanitizeText(e.getKey().toString());
                if (hasText(k)) {
                    cleanSubMap.put(k, sanitizeValue(e.getValue()));
                }
            }
            return cleanSubMap;
        }
        return val;
    }

    private String sanitizeText(String input) {
        if (input == null) {
            return null;
        }
        return input.replace("\u0000", "");
    }

    private String generateDeterministicId(String destination, String prefixOrTitle, String content) {
        String rawKey = (destination != null ? destination.trim().toLowerCase() : "") + "::"
                + (prefixOrTitle != null ? prefixOrTitle.trim().toLowerCase() : "") + "::"
                + (content != null ? content.trim().toLowerCase() : "");
        return UUID.nameUUIDFromBytes(rawKey.getBytes(StandardCharsets.UTF_8)).toString();
    }

    private boolean hasText(String str) {
        return str != null && !str.isBlank();
    }

    private void putIfText(Map<String, Object> map, String key, String val) {
        if (hasText(val)) map.put(key, val.trim());
    }

    private void appendField(StringBuilder sb, String label, String val) {
        if (hasText(val)) sb.append(label).append(val.trim()).append("\n");
    }
}

