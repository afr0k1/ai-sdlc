import java.util.List;
import java.util.Objects;
import java.util.Optional;

public final class OrderFilter {
    public enum Status { NEW, PAID, CANCELLED }

    public record Order(String id, String customerId, Status status) {}

    private OrderFilter() {}

    public static List<Order> filter(List<Order> orders, String currentCustomerId, Optional<Status> status) {
        if (currentCustomerId == null || currentCustomerId.isBlank()) {
            throw new IllegalArgumentException("Current customer is required");
        }
        Objects.requireNonNull(status, "status");
        return orders.stream()
                .filter(order -> currentCustomerId.equals(order.customerId()))
                .filter(order -> status.isEmpty() || order.status() == status.get())
                .toList();
    }
}
