package com.wxn.chatbot;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;
import com.wxn.chatbot.autoguia.repository.KnowledgeGapRepository.Reason;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** Opt-in API flow against a fresh Flyway-backed PostgreSQL database and a local fake embeddings endpoint. */
@EnabledIfEnvironmentVariable(named = "WXN_INTEGRATION_TEST", matches = "true")
@ActiveProfiles({ "dev", "legacy" })
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
        "wxn.dev.api-key=integration-test-key-minimum-32-characters",
        "openbot.support.enabled=true",
        "wxn.autoguia.embedding.enabled=true",
        "wxn.autoguia.embedding.provider=fixture-provider",
        "wxn.autoguia.embedding.model=fixture-model-v1",
        "wxn.autoguia.embedding.dimension=2",
        "wxn.autoguia.embedding.api-key=fixture-only-key",
        "wxn.autoguia.embedding.connect-timeout=PT2S",
        "wxn.autoguia.embedding.timeout=PT2S",
        "wxn.autoguia.indexing.enabled=true",
        "wxn.autoguia.indexing.delay=PT0.1S",
        "wxn.autoguia.indexing.lease=PT30S",
        "wxn.autoguia.rag.enabled=true",
        "wxn.autoguia.generation.enabled=true",
    }
)
class KnowledgeAdminIntegrationTest {

    private static final String DEV_KEY = "integration-test-key-minimum-32-characters";
    private static final AtomicInteger EMBEDDING_REQUESTS = new AtomicInteger();
    private static final HttpServer EMBEDDING_SERVER = startEmbeddingServer();

    @Autowired
    TestRestTemplate http;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    com.wxn.chatbot.user.service.UserService accountUsers;

    @Autowired
    com.wxn.chatbot.autoguia.service.KnowledgeArticleService articles;

    @Autowired
    com.wxn.chatbot.autoguia.embedding.KnowledgeEmbeddingProvider embeddings;

    @Autowired
    com.wxn.chatbot.autoguia.repository.KnowledgeRetrievalRepository retrieval;

    @Autowired
    com.wxn.chatbot.autoguia.service.KnowledgeGapService knowledgeGaps;

    @Autowired
    com.wxn.chatbot.conversation.repository.ConversationActivityRepository conversationActivities;

    @org.springframework.test.context.bean.override.mockito.MockitoBean
    com.wxn.chatbot.openbot.SupportProperties botSettings;

    @org.springframework.test.context.bean.override.mockito.MockitoBean
    com.wxn.chatbot.autoguia.generation.KnowledgeAnswerGenerator answerGenerator;

    private HttpHeaders adminHeaders;

    @DynamicPropertySource
    static void embeddingEndpoint(DynamicPropertyRegistry registry) {
        registry.add(
            "wxn.autoguia.embedding.endpoint",
            () -> "http://127.0.0.1:" + EMBEDDING_SERVER.getAddress().getPort()
        );
    }

    private static HttpServer startEmbeddingServer() {
        try {
            var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/v1/embeddings", exchange -> {
                exchange.getRequestBody().readAllBytes();
                EMBEDDING_REQUESTS.incrementAndGet();
                byte[] response = "{\"data\":[{\"embedding\":[1.0,0.0]}]}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
                exchange.close();
            });
            server.start();
            return server;
        } catch (java.io.IOException failure) {
            throw new ExceptionInInitializerError(failure);
        }
    }

    @AfterAll
    static void stopEmbeddingServer() {
        EMBEDDING_SERVER.stop(0);
    }

    @BeforeEach
    void authenticateAdmin() {
        var request = LocalFlowIntegrationTest.account(
            "Admin RAG fixture",
            com.wxn.chatbot.user.entity.UserRole.ADMIN,
            List.of()
        );
        accountUsers.create(request);
        adminHeaders = login(request);
    }

    @Test
    void publishesThroughHttpPreviewsPublishedVersionAndKeepsDraftUnpublished() throws Exception {
        assertThat(
            jdbc.queryForList(
                "select version from flyway_schema_history where success = true and version between '17' and '22'",
                String.class
            )
        ).contains("17", "18", "19", "20", "21", "22");
        String requestId = UUID.randomUUID().toString();
        String conversationId = "64b000000000000000000001";
        long gapCount = knowledgeGaps.page(0, 1).total();
        knowledgeGaps.record(requestId, conversationId, Reason.INSUFFICIENT_EVIDENCE);
        knowledgeGaps.record(requestId, conversationId, Reason.NO_SOURCE);
        JsonNode gapPage = exchange(
            "/api/admin/knowledge/gaps?page=0&size=10",
            HttpMethod.GET,
            null,
            adminHeaders,
            HttpStatus.OK
        );
        assertThat(gapPage.path("total").asLong()).isEqualTo(gapCount + 1);
        JsonNode gap = gapPage.path("items").get(0);
        assertThat(gap.path("requestId").asText()).isEqualTo(requestId);
        assertThat(gap.path("reason").asText()).isEqualTo("INSUFFICIENT_EVIDENCE");
        assertThat(gap.path("conversationId").asText()).isEqualTo(conversationId);
        assertThat(gap.has("question")).isFalse();
        assertThat(gap.has("message")).isFalse();
        JsonNode convertedGap = exchange(
            "/api/admin/knowledge/gaps/" + gap.path("id").asLong() + "/draft",
            HttpMethod.POST,
            Map.of("title", "Sugestão da lacuna", "category", "assistência", "content", "Rascunho fictício"),
            adminHeaders,
            HttpStatus.OK
        );
        long gapDraftId = convertedGap.path("draft").path("article").path("id").asLong();
        assertThat(convertedGap.path("created").asBoolean()).isTrue();
        assertThat(convertedGap.path("draft").path("article").path("status").asText()).isEqualTo("DRAFT");
        JsonNode repeatedConversion = exchange(
            "/api/admin/knowledge/gaps/" + gap.path("id").asLong() + "/draft",
            HttpMethod.POST,
            Map.of("title", "Sugestão repetida", "category", "assistência", "content", "Ignorado"),
            adminHeaders,
            HttpStatus.OK
        );
        assertThat(repeatedConversion.path("created").asBoolean()).isFalse();
        assertThat(repeatedConversion.path("draft").path("article").path("id").asLong()).isEqualTo(
            gapDraftId
        );
        int beforeEmbeddings = EMBEDDING_REQUESTS.get();
        String uniqueTerm = "rag" + UUID.randomUUID().toString().replace("-", "");

        JsonNode created = exchange(
            "/api/admin/knowledge/articles",
            HttpMethod.POST,
            Map.of(
                "title",
                "Revisão " + uniqueTerm,
                "category",
                "manutenção",
                "content",
                "Procedimento " + uniqueTerm + ": troque o filtro de ar a cada revisão."
            ),
            adminHeaders,
            HttpStatus.CREATED
        );
        long articleId = created.path("article").path("id").asLong();
        JsonNode firstVersion = created.path("versions").get(0);
        long firstVersionId = firstVersion.path("id").asLong();

        JsonNode queued = exchange(
            publishPath(articleId, firstVersionId),
            HttpMethod.POST,
            Map.of(),
            adminHeaders,
            HttpStatus.ACCEPTED
        );
        assertThat(queued.path("status").asText()).isIn("PENDING", "PROCESSING", "COMPLETED");
        JsonNode status = awaitCompleted(articleId, firstVersionId);
        assertThat(status.path("attempts").asInt()).isPositive();
        assertThat(EMBEDDING_REQUESTS.get()).isGreaterThan(beforeEmbeddings);
        String question = "Procedimento " + uniqueTerm + " filtro de ar";
        var queryEmbedding = embeddings.embed(question);
        assertThat(retrieval.searchHybrid(question, queryEmbedding, 5, 0.25)).isNotEmpty();

        JsonNode preview = exchange(
            "/api/admin/knowledge/preview",
            HttpMethod.POST,
            Map.of("question", question, "limit", 5),
            adminHeaders,
            HttpStatus.OK
        );
        assertThat(preview.path("mode").asText()).isEqualTo("HYBRID");
        JsonNode publishedSource = sourceForArticle(preview, articleId);
        assertThat(publishedSource).isNotNull();
        assertThat(publishedSource.path("versionId").asLong()).isEqualTo(firstVersionId);
        assertThat(publishedSource.path("versionNumber").asInt()).isEqualTo(1);
        assertThat(publishedSource.path("content").asText()).contains("filtro de ar");

        JsonNode revision = exchange(
            "/api/admin/knowledge/articles/" + articleId + "/revisions",
            HttpMethod.POST,
            Map.of(
                "title",
                "Revisão do óleo",
                "category",
                "manutenção",
                "content",
                "Troque o óleo a cada revisão."
            ),
            adminHeaders,
            HttpStatus.CREATED
        );
        long draftVersionId = revision.path("versions").get(0).path("id").asLong();
        var mixedBatch = List.of(
            new com.wxn.chatbot.autoguia.service.KnowledgeArticleService.IndexedChunk(
                0,
                "Trecho A",
                new com.wxn.chatbot.autoguia.domain.EmbeddingVector(
                    "fixture-provider",
                    "fixture-model-v1",
                    2,
                    List.of(1.0, 0.0)
                )
            ),
            new com.wxn.chatbot.autoguia.service.KnowledgeArticleService.IndexedChunk(
                1,
                "Trecho B",
                new com.wxn.chatbot.autoguia.domain.EmbeddingVector(
                    "other-provider",
                    "fixture-model-v1",
                    2,
                    List.of(0.0, 1.0)
                )
            )
        );
        org.junit.jupiter.api.Assertions.assertThrows(com.wxn.chatbot.common.ApiException.class, () ->
            articles.publish(articleId, draftVersionId, mixedBatch)
        );
        assertThat(articles.get(articleId).article().currentVersionId()).isEqualTo(firstVersionId);

        JsonNode stillPublished = exchange(
            "/api/admin/knowledge/preview",
            HttpMethod.POST,
            Map.of("question", question, "limit", 5),
            adminHeaders,
            HttpStatus.OK
        );
        JsonNode stillPublishedSource = sourceForArticle(stillPublished, articleId);
        assertThat(stillPublishedSource).isNotNull();
        assertThat(stillPublishedSource.path("versionId").asLong()).isEqualTo(firstVersionId);
        assertThat(stillPublishedSource.path("versionNumber").asInt()).isEqualTo(1);

        JsonNode archived = exchange(
            "/api/admin/knowledge/articles/" + articleId + "/archive",
            HttpMethod.POST,
            Map.of(),
            adminHeaders,
            HttpStatus.OK
        );
        assertThat(archived.path("article").path("status").asText()).isEqualTo("ARCHIVED");
        var validDelayedChunks = List.of(
            new com.wxn.chatbot.autoguia.service.KnowledgeArticleService.IndexedChunk(
                0,
                "Trecho atrasado",
                new com.wxn.chatbot.autoguia.domain.EmbeddingVector(
                    "fixture-provider",
                    "fixture-model-v1",
                    2,
                    List.of(1.0, 0.0)
                )
            )
        );
        org.junit.jupiter.api.Assertions.assertThrows(com.wxn.chatbot.common.ApiException.class, () ->
            articles.publish(articleId, draftVersionId, validDelayedChunks)
        );
        assertThat(articles.get(articleId).article().currentVersionId()).isEqualTo(firstVersionId);
        JsonNode archivedPreview = exchange(
            "/api/admin/knowledge/preview",
            HttpMethod.POST,
            Map.of("question", question, "limit", 5),
            adminHeaders,
            HttpStatus.OK
        );
        assertThat(sourceForArticle(archivedPreview, articleId)).isNull();

        long departmentId = jdbc.queryForObject(
            "insert into departments(name, color) values (?, ?) returning id",
            Long.class,
            "RAG fixture " + UUID.randomUUID(),
            "#2563EB"
        );
        var attendant = LocalFlowIntegrationTest.account(
            "Attendant RAG fixture",
            com.wxn.chatbot.user.entity.UserRole.ATTENDANT,
            List.of(departmentId)
        );
        accountUsers.create(attendant);
        HttpHeaders attendantHeaders = login(attendant);
        assertThat(
            exchangeRaw(
                "/api/admin/knowledge/preview",
                HttpMethod.POST,
                Map.of("question", "Como trocar o filtro de ar?", "limit", 5),
                attendantHeaders
            ).getStatusCode()
        ).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(
            exchangeRaw(
                publishPath(articleId, draftVersionId),
                HttpMethod.POST,
                Map.of(),
                attendantHeaders
            ).getStatusCode()
        ).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(
            exchangeRaw(
                "/api/admin/knowledge/articles/" + articleId + "/archive",
                HttpMethod.POST,
                Map.of(),
                attendantHeaders
            ).getStatusCode()
        ).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(
            exchangeRaw("/api/admin/knowledge/gaps", HttpMethod.GET, null, attendantHeaders).getStatusCode()
        ).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(
            exchangeRaw(
                "/api/admin/knowledge/gaps/" + gap.path("id").asLong() + "/draft",
                HttpMethod.POST,
                Map.of("title", "Negado", "category", "x", "content", "x"),
                attendantHeaders
            ).getStatusCode()
        ).isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    void routesAContinuousMockConversationAndSeparatesProviderFailureFromGaps() throws Exception {
        long author = jdbc.queryForObject("select max(id) from users", Long.class);
        String marker = "homologacaoerp" + UUID.randomUUID().toString().replace("-", "");
        String firstAnswer = "A WXN integra software ao ERP da empresa.";
        String nextAnswer = "A integração conecta processos e sincroniza dados entre sistemas.";
        var draft = articles.create(
            new com.wxn.chatbot.autoguia.service.KnowledgeArticleService.Input(
                marker,
                "Integrações",
                firstAnswer + " " + nextAnswer
            ),
            author
        );
        articles.publish(
            draft.article().id(),
            draft.versions().getFirst().id(),
            List.of(
                new com.wxn.chatbot.autoguia.service.KnowledgeArticleService.IndexedChunk(
                    0,
                    firstAnswer + " " + nextAnswer,
                    embeddings.embed(marker)
                )
            )
        );
        long channel = exchange(
            "/api/whatsapp/channels",
            HttpMethod.POST,
            Map.of("name", marker, "provider", "MOCK", "phoneNumber", "+12025550167"),
            adminHeaders,
            HttpStatus.CREATED
        )
            .path("id")
            .asLong();
        long bot = exchange(
            "/api/members",
            HttpMethod.POST,
            Map.of("name", marker, "type", "BOT"),
            adminHeaders,
            HttpStatus.CREATED
        )
            .path("id")
            .asLong();
        when(botSettings.enabled()).thenReturn(true);
        when(botSettings.autoAssignBotId()).thenReturn(bot);
        when(botSettings.autoAssignChannelId()).thenReturn(channel);
        when(answerGenerator.selectEvidence(anyString(), anyList())).thenAnswer(call -> {
            String question = call.getArgument(0);
            if (question.contains("indisponível")) {
                throw new IllegalStateException("Fixture de indisponibilidade");
            }
            if (
                question.contains("E como funciona?") &&
                question.contains("Assunto anterior, apenas para identificar a referência: " + marker)
            ) {
                return nextAnswer;
            }
            return question.equals(marker) ? firstAnswer : "";
        });

        String id = sendMock(channel, "+12025550168", marker);
        String conversation = "/api/conversations/" + id;
        awaitConversation(() -> conversationValue(conversation, "status").equals("WAITING_CUSTOMER"));
        assertThat(conversationValue(conversation + "/messages", "")).contains(firstAnswer);
        assertThat(sendMock(channel, "+12025550168", "E como funciona?")).isEqualTo(id);
        awaitConversation(() -> conversationValue(conversation + "/messages", "").contains(nextAnswer));
        assertThat(sendMock(channel, "+12025550168", "E quanto custa?")).isEqualTo(id);
        awaitConversation(() -> wasHandedOff(id));
        assertThat(conversationValue(conversation, "status")).isEqualTo("PENDING");
        assertThat(gapReasons(id)).containsExactly("INSUFFICIENT_EVIDENCE");

        String degraded = sendMock(channel, "+12025550169", marker + " indisponível");
        awaitConversation(() -> wasHandedOff(degraded));
        assertThat(conversationValue("/api/conversations/" + degraded, "status")).isEqualTo("PENDING");
        assertThat(gapReasons(degraded)).isEmpty();
    }

    private boolean wasHandedOff(String conversationId) {
        return conversationActivities.existsByConversationIdAndEvent(
            new org.bson.types.ObjectId(conversationId),
            com.wxn.chatbot.conversation.model.ConversationActivityType.BOT_HANDOFF_TO_QUEUE
        );
    }

    private String sendMock(long channel, String sender, String content) {
        return exchange(
            "/api/dev/whatsapp/mock/inbound",
            HttpMethod.POST,
            Map.of(
                "channelId",
                channel,
                "senderPhone",
                sender,
                "content",
                content,
                "externalMessageId",
                UUID.randomUUID().toString()
            ),
            adminHeaders,
            HttpStatus.OK
        )
            .path("conversationId")
            .asText();
    }

    private String conversationValue(String path, String field) {
        var result = exchange(path, HttpMethod.GET, null, adminHeaders, HttpStatus.OK);
        return field.isEmpty() ? result.toString() : result.path(field).asText("null");
    }

    private List<String> gapReasons(String conversationId) {
        return jdbc.queryForList(
            "select reason from knowledge_gaps where conversation_id = ?",
            String.class,
            conversationId
        );
    }

    private static void awaitConversation(java.util.function.BooleanSupplier condition)
        throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(100);
        }
        assertThat(condition.getAsBoolean()).as("Conversa deve atingir o estado esperado").isTrue();
    }

    @Test
    void evaluatesFixedDeterministicRetrievalCorpusAcrossTextVectorAndHybridModes() {
        long authorId = jdbc.queryForObject("select id from users order by id desc limit 1", Long.class);
        String marker = "evaluation" + UUID.randomUUID().toString().replace("-", "");
        List<EvaluationArticle> corpus = List.of(
            new EvaluationArticle(
                "Garantia de fábrica",
                "garantia",
                "A cobertura de garantia de fábrica protege contra defeitos de fabricação no prazo do certificado.",
                vector(marker, 1.0, 0.0, 0.0, 0.0)
            ),
            new EvaluationArticle(
                "Revisão preventiva",
                "manutenção",
                "A revisão preventiva inclui troca de óleo e filtro conforme o manual do fabricante.",
                vector(marker, 0.0, 1.0, 0.0, 0.0)
            ),
            new EvaluationArticle(
                "Assistência técnica autorizada",
                "assistência",
                "Para conserto de aparelho com defeito, solicite atendimento de assistência técnica autorizada.",
                vector(marker, 0.0, 0.0, 1.0, 0.0)
            ),
            new EvaluationArticle(
                "Abertura de chamado",
                "suporte",
                "Para abrir um chamado de suporte, informe o número de série e descreva o problema.",
                vector(marker, 0.0, 0.0, 0.0, 1.0)
            )
        );
        List<Long> articleIds = new java.util.ArrayList<>();
        for (EvaluationArticle entry : corpus) {
            var draft = articles.create(
                new com.wxn.chatbot.autoguia.service.KnowledgeArticleService.Input(
                    entry.title() + " " + marker,
                    entry.category(),
                    entry.content()
                ),
                authorId
            );
            long articleId = draft.article().id();
            long versionId = draft.versions().get(0).id();
            articles.publish(
                articleId,
                versionId,
                List.of(
                    new com.wxn.chatbot.autoguia.service.KnowledgeArticleService.IndexedChunk(
                        0,
                        entry.content(),
                        entry.embedding()
                    )
                )
            );
            articleIds.add(articleId);
        }

        List<EvaluationQuestion> questions = List.of(
            new EvaluationQuestion(
                "literal",
                "cobertura garantia fábrica",
                vector(marker, 1.0, 0.0, 0.0, 0.0),
                articleIds.get(0)
            ),
            new EvaluationQuestion(
                "paráfrase",
                "produto apresentou defeito após a compra, qual proteção existe",
                vector(marker, 1.0, 0.0, 0.0, 0.0),
                articleIds.get(0)
            ),
            new EvaluationQuestion(
                "termo exato",
                "abrir chamado suporte número série",
                vector(marker, 0.0, 0.0, 0.0, 1.0),
                articleIds.get(3)
            ),
            new EvaluationQuestion(
                "sem cobertura",
                "segunda via boleto condomínio",
                vector(marker, 0.5, 0.5, 0.5, 0.5),
                null
            )
        );

        EvaluationMetrics text = evaluate(questions, Mode.TEXT, marker);
        EvaluationMetrics vector = evaluate(questions, Mode.VECTOR, marker);
        EvaluationMetrics hybrid = evaluate(questions, Mode.HYBRID, marker);

        assertThat(vector.hitAtOne()).isEqualTo(3);
        assertThat(vector.hitAtFive()).isEqualTo(3);
        assertThat(vector.correctAbsence()).isEqualTo(1);
        assertThat(hybrid.hitAtOne()).isEqualTo(3);
        assertThat(hybrid.hitAtFive()).isEqualTo(3);
        assertThat(hybrid.correctAbsence()).isEqualTo(1);
        assertThat(text.correctAbsence()).isEqualTo(1);
        System.out.printf(
            "RAG functional evaluation (deterministic fixture, k=1,5): text=%s vector=%s hybrid=%s%n",
            text,
            vector,
            hybrid
        );
    }

    private EvaluationMetrics evaluate(List<EvaluationQuestion> questions, Mode mode, String marker) {
        List<Long> durations = new ArrayList<>();
        int hitAtOne = 0;
        int hitAtFive = 0;
        int correctAbsence = 0;
        for (EvaluationQuestion question : questions) {
            Supplier<
                List<com.wxn.chatbot.autoguia.repository.KnowledgeRetrievalRepository.SourceChunk>
            > search = () ->
                switch (mode) {
                    case TEXT -> retrieval.searchText(marker + " " + question.text(), 5);
                    case VECTOR -> retrieval.searchHybrid(
                        "opaque vector fixture " + question.name(),
                        question.embedding(),
                        5,
                        0.9
                    );
                    case HYBRID -> retrieval.searchHybrid(
                        marker + " " + question.text(),
                        question.embedding(),
                        5,
                        0.9
                    );
                };
            List<com.wxn.chatbot.autoguia.repository.KnowledgeRetrievalRepository.SourceChunk> results =
                List.of();
            for (int repeat = 0; repeat < 20; repeat++) {
                long started = System.nanoTime();
                results = search.get();
                durations.add(TimeUnit.NANOSECONDS.toMicros(System.nanoTime() - started));
            }
            if (question.expectedArticleId() == null) {
                if (results.isEmpty()) {
                    correctAbsence++;
                }
            } else if (!results.isEmpty() && results.get(0).articleId() == question.expectedArticleId()) {
                hitAtOne++;
            }
            if (
                question.expectedArticleId() != null &&
                results
                    .stream()
                    .limit(5)
                    .anyMatch(result -> result.articleId() == question.expectedArticleId())
            ) {
                hitAtFive++;
            }
        }
        Collections.sort(durations);
        long p50 = durations.get(durations.size() / 2);
        long p95 = durations.get((int) Math.ceil(durations.size() * 0.95) - 1);
        return new EvaluationMetrics(hitAtOne, hitAtFive, correctAbsence, durations.size(), p50, p95);
    }

    private static com.wxn.chatbot.autoguia.domain.EmbeddingVector vector(
        String marker,
        double first,
        double second,
        double third,
        double fourth
    ) {
        return new com.wxn.chatbot.autoguia.domain.EmbeddingVector(
            "evaluation-fixture",
            marker,
            4,
            List.of(first, second, third, fourth)
        );
    }

    private record EvaluationArticle(
        String title,
        String category,
        String content,
        com.wxn.chatbot.autoguia.domain.EmbeddingVector embedding
    ) {}

    private record EvaluationQuestion(
        String name,
        String text,
        com.wxn.chatbot.autoguia.domain.EmbeddingVector embedding,
        Long expectedArticleId
    ) {}

    private record EvaluationMetrics(
        int hitAtOne,
        int hitAtFive,
        int correctAbsence,
        int measuredQueries,
        long p50Micros,
        long p95Micros
    ) {}

    private enum Mode {
        TEXT,
        VECTOR,
        HYBRID,
    }

    private JsonNode awaitCompleted(long articleId, long versionId) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        JsonNode status;
        do {
            status = exchange(
                publishPath(articleId, versionId),
                HttpMethod.GET,
                null,
                adminHeaders,
                HttpStatus.OK
            );
            if ("COMPLETED".equals(status.path("status").asText())) {
                return status;
            }
            if ("FAILED".equals(status.path("status").asText())) {
                throw new AssertionError("Indexing job failed: " + status.path("error").asText());
            }
            Thread.sleep(100);
        } while (System.nanoTime() < deadline);
        throw new AssertionError("Indexing job did not complete in the isolated fixture");
    }

    private HttpHeaders login(com.wxn.chatbot.user.dto.UserDtos.Create user) {
        var headers = new HttpHeaders();
        headers.set("X-Dev-Api-Key", DEV_KEY);
        var session = http.exchange(
            "/api/auth/session",
            HttpMethod.GET,
            new HttpEntity<>(headers),
            JsonNode.class
        );
        headers.set(
            HttpHeaders.COOKIE,
            session.getHeaders().getFirst(HttpHeaders.SET_COOKIE).split(";", 2)[0]
        );
        headers.set("X-CSRF-Token", session.getBody().path("csrfToken").asText());
        var result = http.exchange(
            "/api/auth/login",
            HttpMethod.POST,
            new HttpEntity<>(Map.of("username", user.username(), "password", user.password()), headers),
            JsonNode.class
        );
        assertThat(result.getStatusCode()).isEqualTo(HttpStatus.OK);
        headers.set(
            HttpHeaders.COOKIE,
            result.getHeaders().getFirst(HttpHeaders.SET_COOKIE).split(";", 2)[0]
        );
        headers.set("X-CSRF-Token", result.getBody().path("csrfToken").asText());
        return headers;
    }

    private JsonNode exchange(
        String path,
        HttpMethod method,
        Object body,
        HttpHeaders headers,
        HttpStatus expected
    ) {
        var response = exchangeRaw(path, method, body, headers);
        assertThat(response.getStatusCode()).isEqualTo(expected);
        return response.getBody();
    }

    private org.springframework.http.ResponseEntity<JsonNode> exchangeRaw(
        String path,
        HttpMethod method,
        Object body,
        HttpHeaders headers
    ) {
        headers.setContentType(MediaType.APPLICATION_JSON);
        return http.exchange(path, method, new HttpEntity<>(body, headers), JsonNode.class);
    }

    private static String publishPath(long articleId, long versionId) {
        return "/api/admin/knowledge/articles/" + articleId + "/versions/" + versionId + "/publish";
    }

    private static JsonNode sourceForArticle(JsonNode preview, long articleId) {
        for (JsonNode source : preview.path("sources")) {
            if (source.path("articleId").asLong() == articleId) {
                return source;
            }
        }
        return null;
    }
}
