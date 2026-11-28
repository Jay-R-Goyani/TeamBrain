/**
 * The one place that decides whether a principal can see a document.
 * Every read path (search, answers, people, agents) has to go through here.
 */
@ApplicationModule(allowedDependencies = {"identity", "shared"})
package com.teambrain.permissions;

import org.springframework.modulith.ApplicationModule;
