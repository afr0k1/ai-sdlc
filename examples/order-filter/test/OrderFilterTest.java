import java.util.Comparator;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class OrderFilterTest {
    private static final String CUSTOMER = "customer-1";
    private static final String OTHER_CUSTOMER = "customer-2";

    @Test
    void filtersByOwnerAndStatus() {
        var otherPaid = new OrderFilter.Order("other-paid", OTHER_CUSTOMER, OrderFilter.Status.PAID);
        var ownPaid = new OrderFilter.Order("own-paid", CUSTOMER, OrderFilter.Status.PAID);
        var ownNew = new OrderFilter.Order("own-new", CUSTOMER, OrderFilter.Status.NEW);
        var ownPaidLater = new OrderFilter.Order("own-paid-later", CUSTOMER, OrderFilter.Status.PAID);
        var orders = List.of(otherPaid, ownPaid, ownNew, ownPaidLater);

        assertEquals(List.of(ownPaid, ownPaidLater),
                byId(OrderFilter.filter(orders, CUSTOMER, Optional.of(OrderFilter.Status.PAID))));
        assertEquals(List.of(),
                OrderFilter.filter(orders, CUSTOMER, Optional.of(OrderFilter.Status.CANCELLED)));
    }

    @Test
    void clearingStatusStillLimitsToOwner() {
        var ownCancelled = new OrderFilter.Order("own-cancelled", CUSTOMER, OrderFilter.Status.CANCELLED);
        var otherNew = new OrderFilter.Order("other-new", OTHER_CUSTOMER, OrderFilter.Status.NEW);
        var ownPaid = new OrderFilter.Order("own-paid", CUSTOMER, OrderFilter.Status.PAID);
        var orders = List.of(ownCancelled, otherNew, ownPaid);

        assertEquals(List.of(ownPaid), OrderFilter.filter(orders, CUSTOMER, Optional.of(OrderFilter.Status.PAID)));
        assertEquals(List.of(ownCancelled, ownPaid), byId(OrderFilter.filter(orders, CUSTOMER, Optional.empty())));
        assertEquals(List.of(), OrderFilter.filter(orders, "customer-without-orders", Optional.empty()));
    }

    // Sorting is a separate acceptance criterion so filtering must not assert iteration order.
    private static List<OrderFilter.Order> byId(List<OrderFilter.Order> orders) {
        return orders.stream().sorted(Comparator.comparing(OrderFilter.Order::id)).toList();
    }
}
