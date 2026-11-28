/**
 * Pulls content and its permissions from Drive, Confluence, Jira, Slack and GitHub.
 * Publishes events rather than calling search/answers directly.
 */
@ApplicationModule(allowedDependencies = {"documents", "permissions", "identity", "shared"})
package com.teambrain.connectors;

import org.springframework.modulith.ApplicationModule;
