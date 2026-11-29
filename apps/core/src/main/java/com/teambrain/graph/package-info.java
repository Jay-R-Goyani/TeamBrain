/**
 * The company knowledge graph: people, teams, projects, services, technologies, topics and
 * decisions, the relationships between them, and the evidence behind every relationship. Facts are
 * extracted from indexed documents and the identity directory; they are shown to a user only
 * through evidence that user can read.
 */
@ApplicationModule(allowedDependencies = {"documents", "documents::graph", "identity", "permissions", "search", "shared",
        "platform"})
package com.teambrain.graph;

import org.springframework.modulith.ApplicationModule;
