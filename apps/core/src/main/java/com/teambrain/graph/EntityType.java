package com.teambrain.graph;

public enum EntityType {
    PERSON, TEAM, PROJECT, SERVICE, TECHNOLOGY, TOPIC, DECISION, INCIDENT;

    /** People and teams come from the company directory and are visible to everyone in the tenant. */
    public boolean fromDirectory() {
        return this == PERSON || this == TEAM;
    }
}
