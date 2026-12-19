import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class OrderFilterSortingTest {
    @Test
    void sortsFilteredOrdersById() {
        var laterPaid = new OrderFilter.Order("order-30", "customer-1", OrderFilter.Status.PAID);
        var otherPaid = new OrderFilter.Order("order-00", "customer-2", OrderFilter.Status.PAID);
        var earlierPaid = new OrderFilter.Order("order-10", "customer-1", OrderFilter.Status.PAID);
        var ownNew = new OrderFilter.Order("order-05", "customer-1", OrderFilter.Status.NEW);
        var middlePaid = new OrderFilter.Order("order-20", "customer-1", OrderFilter.Status.PAID);
        var orders = List.of(laterPaid, otherPaid, earlierPaid, ownNew, middlePaid);

        assertEquals(List.of(earlierPaid, middlePaid, laterPaid),
                OrderFilter.filter(orders, "customer-1", Optional.of(OrderFilter.Status.PAID)));
        assertEquals(List.of(ownNew, earlierPaid, middlePaid, laterPaid),
                OrderFilter.filter(orders, "customer-1", Optional.empty()));
    }
}
