package demo;

import io.github.robsonkades.fletch.Xml;
import io.github.robsonkades.fletch.XmlMapping;

import java.math.BigDecimal;

/**
 * Declares the order example and fixed-width integer mappings used by the
 * lookup benchmarks. The build compiles these factories before running the
 * generator. Each factory also supplies the callbacks at runtime.
 */
public final class Definitions {
    private Definitions() {
    }

    /**
     * An order assembled from the root attribute and a child element.
     *
     * @param id    value of {@code /order@id}, or {@code null} when absent or empty
     * @param total decimal value of {@code /order/total}, or {@code null} when absent or blank
     */
    public record Order(String id, BigDecimal total) {
    }

    /** Collects the last bound identifier and total for one order. */
    private static final class Draft {
        String id;
        BigDecimal total;
    }

    /**
     * Builds the definition used to generate and initialize {@code OrderCode}.
     *
     * @return a mapping that reads the order ID and total into an {@link Order}
     */
    public static XmlMapping<Order> order() {
        return Xml.mapping(Draft::new)
                .attr("/order@id", (d, v) -> d.id = v.asString())
                .text("/order/total", (d, v) -> d.total = v.asDecimal())
                .build(d -> new Order(d.id, d.total));
    }

    /**
     * Reads integer children of {@code r} named {@code f0} through {@code f3}.
     *
     * @return a mapping to a 4-element array indexed by the numeric suffix, with zero for unbound fields
     */
    public static XmlMapping<int[]> elements4() {
        return fields(4, false);
    }

    /**
     * Reads integer children of {@code r} named {@code f0} through {@code f47}.
     *
     * @return a mapping to a 48-element array indexed by the numeric suffix, with zero for unbound fields
     */
    public static XmlMapping<int[]> elements48() {
        return fields(48, false);
    }

    /**
     * Reads integer attributes on {@code r} named {@code f0} through {@code f47}.
     *
     * @return a mapping to a 48-element array indexed by the numeric suffix, with zero for unbound fields
     */
    public static XmlMapping<int[]> attributes48() {
        return fields(48, true);
    }

    private static XmlMapping<int[]> fields(final int count, final boolean attributes) {
        final var builder = Xml.mapping(() -> new int[count]);
        for (int i = 0; i < count; i++) {
            final int index = i;
            if (attributes) {
                builder.attr("/r@f" + i, (d, v) -> d[index] = v.asInt());
            } else {
                builder.text("/r/f" + i, (d, v) -> d[index] = v.asInt());
            }
        }
        return builder.build(d -> d);
    }
}
