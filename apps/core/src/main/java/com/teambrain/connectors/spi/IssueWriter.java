package com.teambrain.connectors.spi;

/**
 * A connector that can create one issue at its source, for an action a person approved. The only write
 * TeamBrain does to a source, and only when the deployment runs actions live. {@code marker} is a label
 * unique to the approved action: an issue that already carries it is returned instead of a second one,
 * so a retry after a timeout never creates a duplicate.
 */
public interface IssueWriter {

    record NewIssue(String projectKey, String issueType, String summary, String description, String priority,
            String marker) {
    }

    record CreatedIssue(String key, String url, boolean alreadyExisted) {
    }

    CreatedIssue createIssue(NewIssue issue) throws ConnectorException;
}
