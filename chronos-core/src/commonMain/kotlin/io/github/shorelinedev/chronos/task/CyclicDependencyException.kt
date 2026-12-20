package io.github.shorelinedev.chronos.task

/**
 * Thrown when a task dependency graph contains a cycle or self-loop, preventing valid topological execution.
 *
 * @param message Diagnostic explanation describing the detected cycle.
 */
public class CyclicDependencyException(message: String) : IllegalArgumentException(message)
