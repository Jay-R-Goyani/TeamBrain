/**
 * Who the user is: maps a logged-in user to a TeamBrain principal, their groups,
 * and their accounts in Google, Atlassian, Slack and GitHub.
 */
@ApplicationModule(allowedDependencies = "shared")
package com.teambrain.identity;

import org.springframework.modulith.ApplicationModule;
