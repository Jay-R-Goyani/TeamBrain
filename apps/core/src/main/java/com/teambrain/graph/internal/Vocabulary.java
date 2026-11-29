package com.teambrain.graph.internal;

import com.teambrain.graph.EntityType;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Technologies and topics the extractor recognizes, each with the names it goes by. A curated list
 * rather than a model: what it finds is predictable and testable, and it doesn't call a word a
 * technology because it's capitalized. Words that are also ordinary English ("React", "Spark",
 * "Mongo") only match with their capital letter; "Go" isn't listed at all.
 */
final class Vocabulary {

    record Term(EntityType type, String name, Pattern pattern) {
    }

    record Match(Term term, int start, int end) {
    }

    private static final List<Term> TERMS = new ArrayList<>();

    static {
        tech("Kafka", "kafka", "apache kafka");
        tech("Redis", "redis");
        tech("Kubernetes", "kubernetes", "k8s");
        tech("PostgreSQL", "postgresql", "postgres", "pgvector");
        tech("MySQL", "mysql");
        tech("MongoDB", "mongodb", "Mongo");
        tech("Elasticsearch", "elasticsearch", "opensearch");
        tech("RabbitMQ", "rabbitmq");
        tech("Java", "java");
        tech("Spring Boot", "spring boot");
        tech("Kotlin", "kotlin");
        tech("Python", "python");
        tech("TypeScript", "typescript");
        tech("Node.js", "node.js", "nodejs");
        tech("React", "React", "React Native");
        tech("GraphQL", "graphql");
        tech("gRPC", "grpc");
        tech("AWS", "aws", "amazon web services");
        tech("Amazon S3", "Amazon S3", "S3");
        tech("GCP", "gcp", "google cloud");
        tech("Docker", "docker");
        tech("Terraform", "terraform");
        tech("Helm", "Helm");
        tech("Jenkins", "jenkins");
        tech("GitHub Actions", "github actions");
        tech("Prometheus", "prometheus");
        tech("Grafana", "grafana");
        tech("Datadog", "datadog");
        tech("OpenTelemetry", "opentelemetry");
        tech("Airflow", "airflow");
        tech("Apache Spark", "Spark", "apache spark");
        tech("Snowflake", "Snowflake");
        tech("dbt", "dbt");
        tech("Debezium", "debezium");
        tech("Salesforce", "salesforce");
        tech("Keycloak", "keycloak");
        tech("Nginx", "nginx");

        topic("Authentication", "authentication", "auth service", "single sign-on", "sso", "oauth", "login flow");
        topic("Caching", "caching", "cache");
        topic("Observability", "observability", "monitoring", "alerting", "tracing");
        topic("Incident response", "incident", "outage", "postmortem", "post-mortem", "rca", "on-call");
        topic("Consumer lag", "consumer lag");
        topic("Load testing", "load testing", "load test", "load tests");
        topic("Event processing", "event processing", "event-driven", "event streaming", "event pipeline");
        topic("Data pipelines", "data pipeline", "data pipelines", "etl");
        topic("API design", "api design", "api architecture", "api contract");
        topic("Payments", "payment gateway", "payments", "checkout");
        topic("Security", "security review", "vulnerability", "penetration test");
        topic("Data migration", "data migration", "schema migration", "cutover");
    }

    private Vocabulary() {
    }

    private static void tech(String name, String... aliases) {
        add(EntityType.TECHNOLOGY, name, aliases);
    }

    private static void topic(String name, String... aliases) {
        add(EntityType.TOPIC, name, aliases);
    }

    // an alias written in lower case matches any case; one with capitals must match exactly
    private static void add(EntityType type, String name, String... aliases) {
        var parts = new ArrayList<String>();
        var exact = new ArrayList<String>();
        for (String a : aliases) {
            (a.equals(a.toLowerCase()) ? parts : exact).add(Pattern.quote(a));
        }
        var alternatives = new ArrayList<String>();
        if (!parts.isEmpty()) {
            alternatives.add("(?i:" + String.join("|", parts) + ")");
        }
        alternatives.addAll(exact);
        TERMS.add(new Term(type, name,
                Pattern.compile("(?<![\\w.@#/-])(?:" + String.join("|", alternatives) + ")(?![\\w-]|\\.\\w)")));
    }

    /** Every recognized term in the text, first occurrence of each. */
    static List<Match> find(String text) {
        var out = new LinkedHashMap<String, Match>();
        if (text == null || text.isBlank()) {
            return List.of();
        }
        for (Term t : TERMS) {
            Matcher m = t.pattern().matcher(text);
            if (m.find()) {
                out.putIfAbsent(t.name(), new Match(t, m.start(), m.end()));
            }
        }
        return List.copyOf(out.values());
    }
}
