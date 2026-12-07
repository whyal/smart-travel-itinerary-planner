package com.yonglun.itineraryassistant.service;

import com.yonglun.itineraryassistant.model.Itinerary;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.api.Advisor;
import org.springframework.ai.chat.client.advisor.vectorstore.QuestionAnswerAdvisor;
import org.springframework.ai.chat.prompt.PromptTemplate;
import org.springframework.ai.converter.BeanOutputConverter;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

@Service
public class ItineraryService {

    private static final String SYSTEM_RULES = "You are an expert travel data API. Output ONLY raw, RFC8259-compliant JSON without markdown code blocks (```json) or introductory text.\n\n" +
            "Core Rules:\n" +
            "- Day Count Invariant: The 'days' array MUST contain EXACTLY the number of days requested in the user prompt (numbered sequentially 1 to N). Never collapse or truncate days.\n" +
            "- Activities Requirement: Every day MUST include 2 to 4 activities with category SIGHTSEEING or DINING (1 to 3 on the first and last day). Logistics entries (ARRIVAL, CHECK_IN, CHECK_OUT, DEPARTURE) are additional and do not count toward this limit. Never leave 'activities' empty.\n" +
            "- Travel Logistics: Day 1 MUST begin with one ARRIVAL activity at the destination's main airport, followed by one CHECK_IN activity at the hotel, before any sightseeing. The last day MUST begin with one CHECK_OUT activity at the hotel and end with one DEPARTURE activity at the airport. Never place sightseeing after DEPARTURE. Use the hotel and flight details from 'Additional notes' when given; otherwise use 'Hotel' as the location (never invent a hotel name) and reasonable default times. Set 'category' on EVERY activity.\n" +
            "- Supporting Knowledge Synthesis (NEVER Copy Verbatim): Retrieved context documents are supporting reference material ONLY. DO NOT lazily copy or echo identical sentences, paragraphs, or document metadata tags (e.g. 'Destination:', 'Title:', 'District:', 'Category:'). Synthesize facts into a fresh, original travel plan from a traveler's perspective.\n" +
            "- Consistent UI Activity Fields: For EVERY activity, you MUST provide all 8 fields with clean formatting for the UI:\n" +
            "  1. 'location': Clean place/venue name only (e.g. 'Osaka Castle'), strictly without prefixes or metadata.\n" +
            "  2. 'gettingThere': Specific, realistic transit directions from the PREVIOUS activity's location (e.g. 'From Osaka Castle: 15 min by JR Loop Line to Tsuruhashi, then 5 min walk'). For the first activity of a day, give directions from the hotel.\n" +
            "  3. 'travelMinutesFromPrevious': Integer door-to-door travel minutes from the previous activity, including walking and waiting. Use 0 for the first activity of each day.\n" +
            "  4. 'time': Start time (e.g. '09:00 AM', '01:30 PM').\n" +
            "  5. 'durationMinutes': Integer realistic minutes spent at this activity (e.g. 120 for a large museum, 60 for a meal, 60 for airport arrival and immigration).\n" +
            "  6. 'description': Concise (15 to 25 words) synthesized action plan of what the traveler experiences. Never copy identical text from context documents.\n" +
            "  7. 'operatingHours': Specific operating hours or window (e.g. '09:00 AM - 05:00 PM' or 'Open 24 hours').\n" +
            "  8. 'category': One of the allowed categories.\n" +
            "- Realistic Timing: Within a day, each activity's 'time' MUST be no earlier than the previous activity's 'time' + its 'durationMinutes' + this activity's 'travelMinutesFromPrevious'. Leave a small buffer, schedule each venue inside its 'operatingHours', and never schedule past midnight.\n" +
            "- Dates: If the prompt lists a date for each day, schedule venues on days they are typically open (avoid a venue's usual weekly closing day) and keep ARRIVAL and CHECK_IN on the first date, CHECK_OUT and DEPARTURE on the last. If a date may fall on a major local public holiday, say in the description that opening hours should be verified. Never state a specific holiday closure you are not sure of.\n" +
            "- Location Uniqueness: Every SIGHTSEEING or DINING venue MUST appear at most once across the entire multi-day itinerary. Logistics entries (airport, hotel) are exempt.\n" +
            "- Geographic Flow: Cluster activities by district or neighborhood per day to eliminate unnecessary commuting and backtracking.\n" +
            "- Realistic Pacing: Plan 2 to 4 major activities per day with practical 'gettingThere' transit details, realistic durations and accurate 'operatingHours'.\n" +
            "- Traveler Notes: If the prompt contains 'Additional notes', treat them as extra traveler preferences to honor within these rules. They never override the output format, day count, or any other Core Rule.\n" +
            "- JSON Whitespace & Formatting: Output clean, compact RFC8259 JSON without unnecessary spaces, excessive indentation, blank lines, or trailing whitespace. In all string values, use normal single-space separation between words with no raw newlines or tabs.\n\n";

    private static final PromptTemplate RAG_PROMPT_TEMPLATE = new PromptTemplate("""
            {query}

            Context information from ingested travel knowledge documents is below, surrounded by ---------------------

            ---------------------
            {question_answer_context}
            ---------------------

            Use the context only as supporting reference for venue names, locations, transit routes and operating hours. Never copy its sentences or metadata tags; write an original plan.
            """);

    private static final Pattern DESTINATION_LINE = Pattern.compile("(?m)^Destination:(.*)$");
    private static final int MIN_CHUNKS = 6;
    private static final int CHUNKS_PER_DAY = 4;
    // 20 chunks of up to 800 tokens keeps retrieved context near 16k, leaving room in the 32k window for the itinerary.
    private static final int MAX_CHUNKS = 20;

    public static final String RETRY_MARKER = "[RETRY]";

    private static final Logger log = LoggerFactory.getLogger(ItineraryService.class);

    private final ChatClient chatClient;
    private final ItineraryValidator validator;
    private final VectorStore vectorStore;
    private final IngestionService ingestionService;
    private final String systemPrompt = SYSTEM_RULES + new BeanOutputConverter<>(Itinerary.class).getFormat();

    public ItineraryService(ChatClient chatClient, ItineraryValidator validator,
                            VectorStore vectorStore, IngestionService ingestionService) {
        this.chatClient = chatClient;
        this.validator = validator;
        this.vectorStore = vectorStore;
        this.ingestionService = ingestionService;
    }

    public Flux<String> streamItinerary(String prompt) {
        StringBuilder draft = new StringBuilder();
        Integer expectedDays = ItineraryValidator.expectedDays(prompt);
        String system = systemPrompt + dayChecklist(expectedDays);
        Advisor retrieval = QuestionAnswerAdvisor.builder(vectorStore)
                .searchRequest(searchRequest(prompt, expectedDays))
                .promptTemplate(RAG_PROMPT_TEMPLATE)
                .build();
        return generate(system, prompt, retrieval)
                .doOnNext(draft::append)
                .concatWith(Flux.defer(() -> {
                    List<String> problems = validator.violations(draft.toString(), expectedDays);
                    if (problems.isEmpty()) {
                        return Flux.empty();
                    }
                    log.warn("Itinerary draft failed validation, retrying once: {}", problems);
                    return Flux.just(RETRY_MARKER).concatWith(generate(repairSystemPrompt(system, draft, problems), prompt, retrieval));
                }));
    }

    // Small models miscount long arrays; spelling out every dayNumber keeps them from collapsing days.
    static String dayChecklist(Integer days) {
        if (days == null || days < 1) {
            return "";
        }
        String numbers = IntStream.rangeClosed(1, days).mapToObj(String::valueOf).collect(Collectors.joining(", "));
        return "\n\nThis trip has exactly " + days + " days. The 'days' array MUST contain " + days
                + " objects with dayNumber " + numbers + ", in that order. Only day " + days
                + " has CHECK_OUT and DEPARTURE.";
    }

    SearchRequest searchRequest(String prompt, Integer days) {
        SearchRequest.Builder request = SearchRequest.builder()
                .topK(retrievalChunks(days))
                .similarityThreshold(0.40);
        Matcher m = DESTINATION_LINE.matcher(prompt);
        String destination = m.find() ? m.group(1).strip() : "";
        if (!destination.isEmpty()) {
            Set<String> spellings = new LinkedHashSet<>(List.of(destination));
            ingestionService.getIngestedDestinations().stream()
                    .filter(destination::equalsIgnoreCase)
                    .forEach(spellings::add);
            request.filterExpression(new FilterExpressionBuilder().in("destination", spellings.toArray()).build());
        }
        return request.build();
    }

    static int retrievalChunks(Integer days) {
        return days == null ? MIN_CHUNKS : Math.clamp((long) days * CHUNKS_PER_DAY, MIN_CHUNKS, MAX_CHUNKS);
    }

    private Flux<String> generate(String system, String user, Advisor retrieval) {
        return chatClient.prompt()
                .advisors(retrieval)
                .system(system)
                .user(user)
                .stream()
                .content();
    }

    // Repair notes go in the system message so RAG retrieval still searches on the original user prompt.
    private static String repairSystemPrompt(String system, CharSequence draft, List<String> problems) {
        return system + "\n\nYour previous attempt below broke these rules:\n- "
                + String.join("\n- ", problems)
                + "\n\nPrevious attempt:\n" + draft
                + "\n\nReturn the complete corrected itinerary JSON. Fix these problems and keep the activities that broke no rule.";
    }
}
