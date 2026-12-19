const STATUS_LABELS = Object.freeze({
  NEW: "Новый",
  PAID: "Оплачен",
  CANCELLED: "Отменён",
});

/** Maps the authorized order-list response to presentation data without changing it. */
export function presentOrders(orders, selectedStatus = "ALL") {
  if (!Array.isArray(orders)) {
    throw new TypeError("Expected an array of orders");
  }
  if (selectedStatus !== "ALL"
      && (typeof selectedStatus !== "string" || !Object.hasOwn(STATUS_LABELS, selectedStatus))) {
    throw new RangeError("Unknown order status filter");
  }

  const rows = [];
  for (const order of orders) {
    if (typeof order?.id !== "string" || !order.id.trim()
        || typeof order.status !== "string" || !Object.hasOwn(STATUS_LABELS, order.status)) {
      continue;
    }
    if (selectedStatus !== "ALL" && order.status !== selectedStatus) {
      continue;
    }
    rows.push({ id: order.id, status: order.status, label: STATUS_LABELS[order.status] });
  }

  const emptyMessage = rows.length > 0 ? null
    : selectedStatus === "ALL" ? "Заказов пока нет." : "Нет заказов с выбранным статусом.";
  return { rows, emptyMessage };
}

/** Renders order data as text nodes, never as HTML. */
export function renderOrderList(container, orders, status = "ALL") {
  const view = presentOrders(orders, status);
  const document = container.ownerDocument;

  if (view.emptyMessage !== null) {
    const message = document.createElement("p");
    message.textContent = view.emptyMessage;
    container.replaceChildren(message);
    return;
  }

  const list = document.createElement("ul");
  for (const row of view.rows) {
    const item = document.createElement("li");
    const id = document.createElement("span");
    const label = document.createElement("span");
    id.textContent = row.id;
    label.textContent = " · " + row.label;
    item.append(id, label);
    list.append(item);
  }
  container.replaceChildren(list);
}
