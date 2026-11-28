/**
 * <b>Audit</b>: append-only record of queries, results, answers and agent
 * actions.
 *
 * <p>Boundary: may use {@code shared} only. Other modules will feed it through
 * application events rather than direct calls.
 *
 * <p>Status: planned. No code yet.
 */
@ApplicationModule(displayName = "Audit", allowedDependencies = {"shared"})
package com.teambrain.audit;

import org.springframework.modulith.ApplicationModule;
