import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import tools.jackson.databind.ObjectMapper;

public final class OrderResponseProbe {
    private static final String OWNER = "synthetic-current-customer";

    private OrderResponseProbe() {}

    public static void main(String[] args) {
        if (args.length != 0) {
            throw new IllegalArgumentException("The order response probe takes no arguments");
        }
        List<OrderFilter.Order> orders = List.of(
                new OrderFilter.Order("order-30-雪<script>", OWNER, OrderFilter.Status.PAID),
                new OrderFilter.Order("foreign-01", "synthetic-other-customer", OrderFilter.Status.PAID),
                new OrderFilter.Order("order-10", OWNER, OrderFilter.Status.NEW),
                new OrderFilter.Order("foreign-02", "synthetic-other-customer", OrderFilter.Status.CANCELLED),
                new OrderFilter.Order("order-20", OWNER, OrderFilter.Status.PAID));

        ObjectMapper mapper = new ObjectMapper();
        var response = new Response(
                1,
                wire(OrderFilter.filter(orders, OWNER, Optional.empty())),
                wire(OrderFilter.filter(orders, OWNER, Optional.of(OrderFilter.Status.PAID))),
                wire(OrderFilter.filter(orders, OWNER, Optional.of(OrderFilter.Status.CANCELLED))));
        byte[] line = (mapper.writeValueAsString(response) + "\n").getBytes(StandardCharsets.UTF_8);
        System.out.write(line, 0, line.length);
        if (System.out.checkError()) {
            throw new IllegalStateException("Could not write order response");
        }
    }

    private static List<Row> wire(List<OrderFilter.Order> orders) {
        return orders.stream().map(order -> new Row(order.id(), order.status())).toList();
    }

    public record Row(String id, OrderFilter.Status status) {}

    public record Response(int version, List<Row> all, List<Row> paid, List<Row> empty) {}
}
