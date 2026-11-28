/**
 * <b>Answers</b>: grounded answer generation with citations.
 *
 * <p>Boundary: may use {@code search}, {@code permissions} (final citation
 * re-check), {@code shared} and {@code platform}. Deliberately <em>not</em>
 * allowed to use {@code documents}, so it can only see content that
 * {@code search} has already authorized.
 *
 * <p>Status: planned. No code yet.
 */
@ApplicationModule(displayName = "Answers", allowedDependencies = {"search", "permissions", "shared", "platform"})
package com.teambrain.answers;

import org.springframework.modulith.ApplicationModule;
