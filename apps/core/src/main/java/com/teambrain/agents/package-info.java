/**
 * Agents: bounded, tool-using runs that gather evidence through the same permission-checked
 * services employees use (search, the knowledge graph, the Expert Finder), hand what they found to
 * the answer pipeline, and may <em>propose</em> actions. Nothing is executed until a person
 * approves exactly that payload. Like {@code answers}, this module can't read documents directly:
 * it only sees what search and the graph already authorized.
 */
@ApplicationModule(allowedDependencies = {"search", "graph", "answers", "permissions", "identity", "audit", "shared",
        "platform"})
package com.teambrain.agents;

import org.springframework.modulith.ApplicationModule;
