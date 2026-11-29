"""Engineering knowledge for the knowledge graph and the expert finder (M5).

Projects, services, decisions, an incident and the people who did the work, spread over pages,
tickets and channel threads the way a real company's would be. The evidence is uneven on purpose:
a clear Kafka expert, a second person with good evidence, someone only thanked in passing, a
technology nobody really owns (Kubernetes), an outdated design note, a first name two people
share, and a project only leadership may see. `m5_truth` records what a correct graph should
conclude, so tests can check the extractor and the ranking against it.

Conventions the TeamBrain extractor relies on:
    metadata.project     canonical project name on every project page, ticket and thread
    tickets              metadata key (ATLAS-12), assignee and reporter (emails), status, priority
    "## Owners"          lines "- <Role>: <Full Name>"
    "## Decision"        one sentence, then "Decided by: <Full Name>[ and <Full Name>]"
    threads              "**<Full Name>**: text" lines, metadata.channel
"""

from __future__ import annotations

from collections import Counter
from datetime import datetime

from kayzen_gen.content import ContentGenerator, section
from kayzen_gen.people import Person, effective_groups

ATLAS = "Project Atlas"
PAYMENTS = "Payment Modernization"
CDP = "Customer Data Platform"
NOTIFICATIONS = "Notification Service"
CRM = "CRM Migration"
NIMBUS = "Project Nimbus"

TECHNOLOGIES = (
    "Kafka",
    "Redis",
    "Kubernetes",
    "PostgreSQL",
    "Java",
    "Spring Boot",
    "MongoDB",
    "AWS",
    "Elasticsearch",
    "React",
)
SERVICES = ("Checkout API", "Notification Service", "Auth Service")


class Cast:
    """Picks distinct people from the directory for each role, by team and title."""

    def __init__(self, gen: ContentGenerator):
        self.gen = gen
        self.used: set[str] = set()

    def take(self, person: Person) -> Person:
        self.used.add(person.email)
        return person

    def pick(self, *teams: str, title: str = "") -> Person:
        pools = [self.gen.by_team.get(t, []) for t in teams]
        # best match first; small companies don't have every title, so fall back step by step
        for wanted in (title, ""):
            for pool in pools:
                for p in pool:
                    if p.email not in self.used and wanted.lower() in p.title.lower():
                        return self.take(p)
        engineers = [p for p in self.gen.people if p.team.startswith("eng")]
        for p in engineers + self.gen.people:
            if p.email not in self.used:
                return self.take(p)
        raise ValueError("not enough people for every role")


def ambiguous_first_name(people: list[Person], preferred: list[Person]) -> str:
    """A first name two or more people share (preferring one of the cast), for a mention that must
    stay unresolved. Without a shared name, one person's first name alone still isn't enough."""
    counts = Counter(p.first_name for p in people)
    for p in preferred:
        if counts[p.first_name] > 1:
            return p.first_name
    shared = sorted(n for n, c in counts.items() if c > 1)
    return shared[0] if shared else preferred[0].first_name


def engineering_knowledge(gen: ContentGenerator) -> dict:
    """Adds the engineering story to the generator's objects and returns its ground truth."""
    name = gen.company
    cast = Cast(gen)
    ceo = cast.take(next(p for p in gen.people if p.manager is None))
    platform_head = cast.pick("eng-platform", title="head")
    kafka_expert = cast.pick("eng-platform", title="platform engineer")
    devops = cast.pick("eng-platform", title="devops")
    notif_owner = cast.pick("eng-platform")
    payments_head = cast.pick("eng-payments", title="head")
    kafka_second = cast.pick("eng-payments", title="senior software engineer")
    redis_owner = cast.pick("eng-payments", title="software engineer")
    security_eng = cast.pick("security", title="security engineer")
    data_head = cast.pick("eng-data", title="head")
    data_eng = cast.pick("eng-data", title="data engineer")
    thanked = cast.pick("eng-data")
    product_head = cast.pick("product", title="head")
    atlas_pm = cast.pick("product", title="product manager")
    crm_pm = cast.pick("product", title="product manager")
    crm_sales = cast.pick("sales", title="account manager")
    crm_eng = cast.pick("eng-data", "eng", "eng-platform", "eng-payments")
    mention = ambiguous_first_name(gen.people, [payments_head, data_head, platform_head])

    engineering = {"groups": ["eng", "product"]}
    eng_only = {"groups": ["eng"]}
    crm_acl = {"groups": ["sales", "product", "eng"]}
    leadership = {"groups": ["leadership"]}
    company = {"company": True}

    def day(y: int, m: int, d: int, hour: int = 10) -> datetime:
        return datetime(y, m, d, hour, 0)

    def add(collection, kind, title, body, author, acl, created, updated=None, **metadata):
        metadata["curated"] = True
        obj = gen._add(
            collection, kind, title, body, author, acl, dates=(created, updated or created), metadata=metadata
        )
        obj.version = 3
        return obj

    def owners(*lines: tuple[str, Person]) -> str:
        return section("Owners", *[f"- {role}: {p.display_name}" for role, p in lines])

    def thread(*lines: tuple[Person, str]) -> str:
        return "\n".join(f"**{p.display_name}**: {text}" for p, text in lines)

    def ticket(key, title, description, assignee, reporter, status, priority, project, acl, created, updated):
        return add(
            "tickets",
            "ticket",
            f"{key}: {title}",
            section("Description", description) + section("Status", status.replace("_", " ").capitalize()),
            reporter,
            acl,
            created,
            updated,
            key=key,
            assignee=assignee.email,
            reporter=reporter.email,
            status=status,
            priority=priority,
            project=project,
        )

    # --- Project Atlas: the event platform ------------------------------------------------------

    rabbitmq_note = add(
        "documents",
        "technical_doc",
        "Atlas design note: message broker (2024)",
        section(
            "Status",
            "Draft from the first Atlas prototype. Superseded by the September 2025 decision record.",
        )
        + section(
            "Proposal",
            f"{ATLAS} will use RabbitMQ for order and inventory events. One queue per consumer, "
            "durable messages, manual acknowledgement.",
        ),
        platform_head,
        engineering,
        day(2024, 3, 12),
        project=ATLAS,
    )
    decision = add(
        "documents",
        "technical_doc",
        "Decision record: Adopt Kafka for asynchronous event processing",
        section(
            "Context",
            f"The RabbitMQ prototype for {ATLAS} could not replay events, and the sale-day load test "
            "dropped messages at 3x peak.",
        )
        + section(
            "Decision",
            f"Adopt Kafka for asynchronous event processing in {ATLAS}, replacing the RabbitMQ prototype.",
            "",
            f"Decided by: {platform_head.display_name} and {kafka_expert.display_name}",
        )
        + section(
            "Consequences",
            "- Topics per event type, keyed by order id; 12 partitions to start.",
            "- Consumers are Java services on Spring Boot, with at-least-once delivery "
            "and idempotent handlers.",
            "- Kafka runs as AWS MSK; the outbox table lives in PostgreSQL.",
        )
        + owners(("Engineering manager", platform_head), ("Event pipeline owner", kafka_expert)),
        kafka_expert,
        engineering,
        day(2025, 9, 8),
        project=ATLAS,
    )
    architecture = add(
        "documents",
        "technical_doc",
        "Project Atlas — Event Pipeline Architecture",
        section(
            "Overview",
            f"{ATLAS} is {name}'s event platform: every order, payment and stock change is published "
            "once and consumed by the services that need it.",
        )
        + section(
            "Design",
            "- Producers write to a PostgreSQL outbox; a relay publishes to Kafka (AWS MSK).",
            "- Topics: order-events, payment-events, inventory-events. Keyed by order or SKU, 12 partitions.",
            "- Consumers are Java 21 services on Spring Boot, one consumer group per service.",
            "- Failed messages go to a dead-letter topic after three retries with backoff.",
        )
        + section(
            "Consumers",
            f"- {NOTIFICATIONS}: order and delivery updates to customers.",
            f"- {CDP}: customer events for profiles and segments.",
            f"- {PAYMENTS}: payment state changes.",
        )
        + owners(
            ("Engineering manager", platform_head),
            ("Event pipeline owner", kafka_expert),
            ("Consumers and retries", kafka_second),
            ("Product", atlas_pm),
        ),
        kafka_expert,
        engineering,
        day(2025, 9, 15),
        day(2025, 11, 28),
        project=ATLAS,
    )
    conventions = add(
        "documents",
        "technical_doc",
        f"Kafka at {name.split()[0]} — conventions for producers and consumers",
        section(
            "Topics",
            "- One topic per event type, named <domain>-events. Keys decide ordering, "
            "so key by the entity id.",
            "- Retention 7 days; compacted topics only for current-state data.",
        )
        + section(
            "Consumers",
            "- Commit offsets after the handler succeeds, never before.",
            "- Handlers must be idempotent: the same event can arrive twice.",
            "- Watch consumer lag per partition; alert when lag grows for 10 minutes.",
        )
        + owners(("Kafka platform", kafka_expert)),
        kafka_expert,
        eng_only,
        day(2025, 10, 2),
        day(2025, 12, 1),
        project=ATLAS,
    )
    rca = add(
        "documents",
        "technical_doc",
        "Kafka consumer lag incident — RCA",
        section(
            "Summary",
            "On 14 November 2025 the order-events consumers in the notifications group fell 40 minutes "
            "behind during the sale. Order confirmations were late; no orders were lost.",
        )
        + section(
            "Root cause",
            "- Two of 12 partitions got most of the traffic: the producer keyed some events by store id.",
            "- The consumer group rebalanced repeatedly: max.poll.interval.ms was too low "
            "for the slow handler.",
        )
        + section(
            "Fix",
            "- Key every order event by order id; raise max.poll.interval.ms; batch the slow handler.",
            f"- Fix implemented by {kafka_second.display_name}.",
        )
        + section("Thanks", f"Thanks to {thanked.display_name} for spotting the lag on the dashboard.")
        + owners(("Incident lead", kafka_expert)),
        kafka_expert,
        eng_only,
        day(2025, 11, 18),
        project=ATLAS,
        incident="2025-11-14 consumer lag",
    )
    atlas_tickets = [
        ticket(
            "ATLAS-12",
            "Load test Kafka consumers at 5x peak",
            "Run the sale-day profile at 5x against the order-events consumers; record lag and throughput.",
            kafka_expert,
            platform_head,
            "done",
            "high",
            ATLAS,
            engineering,
            day(2025, 10, 6),
            day(2025, 10, 24),
        ),
        ticket(
            "ATLAS-19",
            "Incident: Kafka consumer lag on order-events during the sale",
            "Notifications consumers 40 minutes behind. Find the hot partitions and fix the rebalancing.",
            kafka_expert,
            atlas_pm,
            "resolved",
            "highest",
            ATLAS,
            engineering,
            day(2025, 11, 14, 19),
            day(2025, 11, 18),
        ),
        ticket(
            "ATLAS-23",
            "Retries and dead-letter topic for Kafka consumers",
            "Three retries with exponential backoff, then publish to order-events.dlt with the error.",
            kafka_second,
            kafka_expert,
            "done",
            "high",
            ATLAS,
            engineering,
            day(2025, 10, 13),
            day(2025, 11, 7),
        ),
        ticket(
            "ATLAS-31",
            "Create the notification-events topic",
            f"{NOTIFICATIONS} needs its own topic for delivery receipts.",
            kafka_expert,
            notif_owner,
            "in_progress",
            "medium",
            ATLAS,
            engineering,
            day(2025, 12, 3),
            day(2025, 12, 12),
        ),
    ]
    atlas_thread = add(
        "chats",
        "chat_thread",
        "#project-atlas: consumer lag after the sale",
        thread(
            (
                kafka_expert,
                "Lag is back to zero. The hot partitions were keyed by store id; "
                "I've moved everything to order id.",
            ),
            (
                kafka_second,
                "Retries are in too: three attempts, then the dead-letter topic. cc " + thanked.display_name,
            ),
            (platform_head, "Good. Let's write it up as an RCA and add a lag alert per partition."),
            (
                devops,
                "One day we could run the consumers on Kubernetes and autoscale on lag, "
                "but not this quarter.",
            ),
            (
                kafka_expert,
                f"{mention} said the checkout cache TTL is five minutes; "
                "let's confirm before changing the consumer.",
            ),
        ),
        kafka_expert,
        company,
        day(2025, 11, 17, 15),
        channel="project-atlas",
        project=ATLAS,
    )

    # --- Payment Modernization and the Checkout API -----------------------------------------------

    payments_design = add(
        "documents",
        "technical_doc",
        "Payment Modernization — Design",
        section(
            "Goal",
            "Replace the 2019 payment monolith with small Java services on Spring Boot, with payment "
            f"state changes published to Kafka through {ATLAS}.",
        )
        + section(
            "Design",
            "- PostgreSQL per service; Redis for idempotency keys and the Checkout API price cache.",
            "- Payment events go to the payment-events topic; consumers follow the Kafka conventions page.",
        )
        + owners(
            ("Payments lead", payments_head),
            ("Payment events", kafka_second),
            ("Checkout caching", redis_owner),
        ),
        payments_head,
        engineering,
        day(2025, 8, 18),
        day(2025, 11, 20),
        project=PAYMENTS,
    )
    checkout = add(
        "documents",
        "technical_doc",
        "Checkout API — service overview",
        section(
            "What it does",
            "The Checkout API prices the basket, applies offers and hands over to the payment provider.",
        )
        + section(
            "How",
            "- Java 21 on Spring Boot, PostgreSQL for orders.",
            "- Redis caches price lookups for five minutes; the cache is invalidated on price changes.",
            "- Owned by the Payments team.",
        )
        + owners(("Service owner", redis_owner), ("Team lead", payments_head)),
        redis_owner,
        eng_only,
        day(2025, 9, 1),
        day(2025, 12, 2),
        project=PAYMENTS,
        service="Checkout API",
    )
    payments_tickets = [
        ticket(
            "PAY-41",
            "Publish payment state changes to Kafka",
            f"Payment events on payment-events, consumed through {ATLAS}.",
            kafka_second,
            payments_head,
            "done",
            "high",
            PAYMENTS,
            engineering,
            day(2025, 9, 22),
            day(2025, 10, 30),
        ),
        ticket(
            "PAY-44",
            "Redis cache for Checkout API price lookups",
            "Cache prices for five minutes; invalidate on price changes.",
            redis_owner,
            payments_head,
            "done",
            "medium",
            PAYMENTS,
            engineering,
            day(2025, 10, 1),
            day(2025, 10, 21),
        ),
    ]
    payments_thread = add(
        "chats",
        "chat_thread",
        "#payments-modernization: checkout cache",
        thread(
            (
                redis_owner,
                "The Redis price cache is live: p95 for the Checkout API went from 420 ms to 140 ms.",
            ),
            (payments_head, "Nice. Are we invalidating on price changes or waiting for the TTL?"),
            (redis_owner, "Invalidating: the pricing service publishes a change event and we drop the key."),
        ),
        redis_owner,
        engineering,
        day(2025, 10, 22, 12),
        channel="payments-modernization",
        project=PAYMENTS,
    )

    # --- Notification Service --------------------------------------------------------------------

    notifications = add(
        "documents",
        "technical_doc",
        "Notification Service — Design",
        section(
            "What it does",
            "Sends order, delivery and payment updates by SMS, email and push.",
        )
        + section(
            "How",
            f"- Consumes order-events and payment-events from {ATLAS} (Kafka), one consumer group.",
            "- Redis for per-customer rate limits; MongoDB for message templates.",
            "- Owned by the Platform team.",
        )
        + owners(("Service owner", notif_owner), ("Kafka review", kafka_expert)),
        notif_owner,
        engineering,
        day(2025, 9, 29),
        day(2025, 12, 10),
        project=NOTIFICATIONS,
        service="Notification Service",
    )
    notif_ticket = ticket(
        "NOTIF-8",
        "Consume order events from Atlas",
        "Subscribe to order-events and send confirmations within one minute.",
        notif_owner,
        platform_head,
        "done",
        "high",
        NOTIFICATIONS,
        engineering,
        day(2025, 10, 8),
        day(2025, 11, 3),
    )

    # --- Auth Service ---------------------------------------------------------------------------

    auth = add(
        "documents",
        "technical_doc",
        "Auth Service — overview",
        section(
            "What it does",
            "Sign-in, sessions and tokens for the app and the store tablets.",
        )
        + section(
            "How",
            "- Java on Spring Boot; users in PostgreSQL; sessions in Redis.",
            "- Owned by the Security team.",
        )
        + owners(("Service owner", security_eng)),
        security_eng,
        eng_only,
        day(2025, 7, 14),
        day(2025, 11, 25),
        service="Auth Service",
    )

    # --- Customer Data Platform --------------------------------------------------------------------

    cdp = add(
        "documents",
        "technical_doc",
        "Customer Data Platform — Architecture",
        section(
            "Goal",
            "One profile per customer across the app, stores and support, for segments and personalisation.",
        )
        + section(
            "Design",
            f"- Customer events arrive from {ATLAS}.",
            "- Profiles in PostgreSQL; search and segments in Elasticsearch; batch jobs on AWS.",
        )
        + owners(("Owner", data_head), ("Data engineering", data_eng)),
        data_head,
        engineering,
        day(2025, 8, 4),
        day(2025, 11, 14),
        project=CDP,
    )
    cdp_ticket = ticket(
        "CDP-15",
        "Elasticsearch index for customer search",
        "Index profiles in Elasticsearch for support agents' customer search; refresh every minute.",
        data_eng,
        data_head,
        "in_progress",
        "medium",
        CDP,
        engineering,
        day(2025, 11, 10),
        day(2025, 12, 15),
    )
    cdp_thread = add(
        "chats",
        "chat_thread",
        "#customer-data-platform: profile merge rules",
        thread(
            (data_eng, "Merging profiles on verified phone or email only; everything else stays separate."),
            (data_head, "Agreed. Keep the merge log in PostgreSQL so support can explain a merge."),
        ),
        data_eng,
        engineering,
        day(2025, 11, 19, 11),
        channel="customer-data-platform",
        project=CDP,
    )

    # --- CRM Migration -------------------------------------------------------------------------

    crm = add(
        "documents",
        "project_note",
        "CRM Migration — plan",
        section(
            "Goal",
            "Move account management off Salesforce to an in-house CRM by June 2026.",
        )
        + section(
            "Plan",
            "- Export accounts, contacts and open opportunities from Salesforce.",
            "- In-house CRM: React front end, PostgreSQL behind the existing account service.",
            "- Run both in parallel for one quarter; sales signs off on the cut-over.",
        )
        + owners(("Product", crm_pm), ("Sales", crm_sales), ("Engineering", crm_eng)),
        crm_pm,
        crm_acl,
        day(2025, 10, 27),
        day(2025, 12, 8),
        project=CRM,
    )
    crm_ticket = ticket(
        "CRM-6",
        "Export Salesforce accounts and contacts",
        "Nightly export of accounts and contacts with owner and region, loaded into PostgreSQL.",
        crm_eng,
        crm_pm,
        "in_progress",
        "medium",
        CRM,
        crm_acl,
        day(2025, 11, 24),
        day(2025, 12, 16),
    )

    # --- Project Nimbus: leadership only -----------------------------------------------------------

    nimbus = add(
        "documents",
        "project_note",
        "Project Nimbus — acquisition evaluation",
        section(
            "Summary",
            f"{NIMBUS} evaluates acquiring a logistics start-up to bring last-mile delivery in-house.",
        )
        + section(
            "Technical due diligence",
            "- Their platform runs on AWS with MongoDB; fit with our stack is moderate.",
            "- Decision expected at the February 2026 board meeting.",
        )
        + owners(("Sponsor", ceo), ("Lead", product_head)),
        ceo,
        leadership,
        day(2025, 12, 1),
        day(2025, 12, 15),
        project=NIMBUS,
    )
    nimbus_ticket = ticket(
        "NIMBUS-2",
        "Technical due diligence",
        "Review their architecture, data model and on-call load.",
        product_head,
        ceo,
        "in_progress",
        "high",
        NIMBUS,
        leadership,
        day(2025, 12, 2),
        day(2025, 12, 16),
    )
    nimbus_thread = add(
        "chats",
        "chat_thread",
        "#nimbus-private: diligence update",
        thread(
            (ceo, "Board wants a recommendation in February. Where are we on diligence?"),
            (product_head, "Architecture review done; talking to their on-call team next week."),
        ),
        ceo,
        leadership,
        day(2025, 12, 12, 17),
        channel="nimbus-private",
        project=NIMBUS,
    )

    leadership_readers = sorted(p.email for p in gen.people if "leadership" in effective_groups(p))
    return {
        "about": "DEMO DATA. Ground truth for the knowledge graph and the expert finder: who a correct "
        "ranking puts first, who must not count as an expert, what each project uses and why projects "
        "are related. Emails are the generated employees'; nothing here describes real people.",
        "company": name,
        "people": {
            role: {"email": p.email, "name": p.display_name, "team": p.team, "title": p.title}
            for role, p in (
                ("ceo", ceo),
                ("platform_head", platform_head),
                ("kafka_expert", kafka_expert),
                ("kafka_second", kafka_second),
                ("thanked_only", thanked),
                ("devops", devops),
                ("notification_owner", notif_owner),
                ("payments_head", payments_head),
                ("redis_owner", redis_owner),
                ("data_head", data_head),
                ("data_engineer", data_eng),
                ("crm_engineer", crm_eng),
                ("product_head", product_head),
                ("atlas_pm", atlas_pm),
                ("crm_pm", crm_pm),
                ("crm_sales", crm_sales),
                ("security_engineer", security_eng),
            )
        },
        "experts": {
            "Kafka": {
                "strong": [kafka_expert.email],
                "good": [kafka_second.email],
                "not_experts": [thanked.email],
            },
            "Kafka consumer lag": {
                "strong": [kafka_expert.email],
                "good": [kafka_second.email],
                "not_experts": [thanked.email],
            },
            "Redis": {"strong": [redis_owner.email], "good": [], "not_experts": []},
            "Kubernetes": {
                "strong": [],
                "good": [],
                "weak_only": [devops.email],
                "expected": "limited or insufficient evidence: one passing mention, "
                "no ownership or assignment",
            },
            "Elasticsearch": {"strong": [data_eng.email], "good": [data_head.email], "not_experts": []},
            "Salesforce": {
                "strong": [crm_eng.email],
                "good": [crm_pm.email, crm_sales.email],
                "not_experts": [],
            },
        },
        "projects": {
            ATLAS: {
                "owner": platform_head.email,
                "contributors": sorted({kafka_expert.email, kafka_second.email, atlas_pm.email}),
                "not_contributors": [thanked.email],
                "technologies": ["AWS", "Java", "Kafka", "PostgreSQL", "Spring Boot"],
                "mentioned_not_used": ["Kubernetes"],
                "visible_to": engineering,
            },
            PAYMENTS: {
                "owner": payments_head.email,
                "contributors": sorted({kafka_second.email, redis_owner.email}),
                "technologies": ["Java", "Kafka", "PostgreSQL", "Redis", "Spring Boot"],
                "visible_to": engineering,
            },
            NOTIFICATIONS: {
                "owner": notif_owner.email,
                "contributors": [notif_owner.email],
                "technologies": ["Kafka", "MongoDB", "Redis"],
                "visible_to": engineering,
            },
            CDP: {
                "owner": data_head.email,
                "contributors": [data_eng.email],
                "technologies": ["AWS", "Elasticsearch", "PostgreSQL"],
                "visible_to": engineering,
            },
            CRM: {
                "owner": crm_pm.email,
                "contributors": sorted({crm_eng.email, crm_sales.email}),
                "technologies": ["PostgreSQL", "React"],
                "visible_to": crm_acl,
            },
            NIMBUS: {
                "owner": ceo.email,
                "contributors": [product_head.email],
                "technologies": ["AWS", "MongoDB"],
                "visible_to": leadership,
            },
        },
        "services": {
            "Checkout API": {
                "owner": redis_owner.email,
                "team": "eng-payments",
                "technologies": ["Java", "PostgreSQL", "Redis", "Spring Boot"],
            },
            "Notification Service": {
                "owner": notif_owner.email,
                "team": "eng-platform",
                "technologies": ["Kafka", "MongoDB", "Redis"],
            },
            "Auth Service": {
                "owner": security_eng.email,
                "team": "security",
                "technologies": ["Java", "PostgreSQL", "Redis", "Spring Boot"],
            },
        },
        "related_projects": {
            ATLAS: [
                {
                    "project": PAYMENTS,
                    "why": f"shares Kafka, Java and Spring Boot; publishes payment events through {ATLAS}; "
                    f"{kafka_second.display_name} works on both",
                },
                {
                    "project": NOTIFICATIONS,
                    "why": f"consumes {ATLAS} events over Kafka; "
                    f"{kafka_expert.display_name} reviews its Kafka use",
                },
                {"project": CDP, "why": f"receives customer events from {ATLAS}"},
            ]
        },
        "decisions": [
            {
                "text": f"Adopt Kafka for asynchronous event processing in {ATLAS}, "
                "replacing the RabbitMQ prototype.",
                "made_by": [platform_head.email, kafka_expert.email],
                "affects": ATLAS,
                "document": decision.id,
            }
        ],
        "conflicts": [
            {
                "project": ATLAS,
                "outdated": {"technology": "RabbitMQ", "document": rabbitmq_note.id, "updated": "2024-03-12"},
                "current": {"technology": "Kafka", "document": decision.id, "updated": "2025-09-08"},
            }
        ],
        "ambiguous_mentions": [
            {
                "mention": mention,
                "document": atlas_thread.id,
                "candidates": sorted(p.email for p in gen.people if p.first_name == mention),
                "expected": "unresolved: a first name alone never links to a person",
            }
        ],
        "incidents": [
            {"title": rca.title, "ticket": "ATLAS-19", "lead": kafka_expert.email, "document": rca.id}
        ],
        "restricted": {
            "project": NIMBUS,
            "groups": ["leadership"],
            "readers": leadership_readers,
            "objects": sorted(o.id for o in (nimbus, nimbus_ticket, nimbus_thread)),
        },
        "objects": {
            "documents": sorted(
                o.id
                for o in (
                    rabbitmq_note,
                    decision,
                    architecture,
                    conventions,
                    rca,
                    payments_design,
                    checkout,
                    notifications,
                    auth,
                    cdp,
                    crm,
                    nimbus,
                )
            ),
            "tickets": sorted(
                o.id
                for o in [
                    *atlas_tickets,
                    *payments_tickets,
                    notif_ticket,
                    cdp_ticket,
                    crm_ticket,
                    nimbus_ticket,
                ]
            ),
            "chats": sorted(o.id for o in (atlas_thread, payments_thread, cdp_thread, nimbus_thread)),
        },
        "technologies": list(TECHNOLOGIES),
        "services_vocabulary": list(SERVICES),
    }
