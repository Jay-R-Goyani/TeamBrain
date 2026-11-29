package com.teambrain.graph;

import static com.teambrain.graph.EntityType.DECISION;
import static com.teambrain.graph.EntityType.INCIDENT;
import static com.teambrain.graph.EntityType.PERSON;
import static com.teambrain.graph.EntityType.PROJECT;
import static com.teambrain.graph.EntityType.SERVICE;
import static com.teambrain.graph.EntityType.TEAM;
import static com.teambrain.graph.EntityType.TECHNOLOGY;
import static com.teambrain.graph.EntityType.TOPIC;

import java.util.Set;

/** The relationships the graph may hold, each between fixed kinds of entity. Nothing else is stored. */
public enum Relation {
    MEMBER_OF(Set.of(PERSON), Set.of(TEAM)),
    WORKED_ON(Set.of(PERSON), Set.of(PROJECT, SERVICE, INCIDENT)),
    OWNS(Set.of(PERSON), Set.of(PROJECT, SERVICE)),
    // a person mentioned in a project's documents: never counts as having worked on it
    MENTIONED(Set.of(PERSON), Set.of(PROJECT, SERVICE, INCIDENT)),
    WORKED_WITH(Set.of(PERSON), Set.of(TECHNOLOGY, TOPIC)),
    DISCUSSED(Set.of(PERSON), Set.of(TECHNOLOGY, TOPIC)),
    MADE(Set.of(PERSON), Set.of(DECISION)),
    // led or fixed an incident (incident lead, ticket assignee, "fix implemented by")
    RESOLVED(Set.of(PERSON), Set.of(INCIDENT)),
    USES(Set.of(PROJECT, SERVICE), Set.of(TECHNOLOGY)),
    // what a project, service or incident is about; incidents also involve technologies this way
    INVOLVES(Set.of(PROJECT, SERVICE, INCIDENT), Set.of(TOPIC, TECHNOLOGY)),
    OWNED_BY(Set.of(PROJECT, SERVICE), Set.of(TEAM)),
    AFFECTS(Set.of(DECISION, INCIDENT), Set.of(PROJECT, SERVICE));

    private final Set<EntityType> from;
    private final Set<EntityType> to;

    Relation(Set<EntityType> from, Set<EntityType> to) {
        this.from = from;
        this.to = to;
    }

    public boolean allows(EntityType source, EntityType target) {
        return from.contains(source) && to.contains(target);
    }

    public void check(EntityType source, EntityType target) {
        if (!allows(source, target)) {
            throw new IllegalArgumentException(this + " can't connect " + source + " to " + target);
        }
    }
}
