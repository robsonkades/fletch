/**
 * Demonstrates build-time generation and runtime use of Fletch mappings.
 * The build compiles {@link demo.Definitions} and {@link demo.NfeDefinition},
 * generates lookup classes in {@code demo.generated}, then compiles the
 * consumer. Run {@link demo.Main} to check the order mapping with and
 * without a dedicated session.
 */
package demo;
