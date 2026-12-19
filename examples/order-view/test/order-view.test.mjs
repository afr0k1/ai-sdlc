import { describe, test } from "node:test";
import assert from "node:assert/strict";

import { presentOrders, renderOrderList } from "../src/order-view.mjs";

describe("OrderView", () => {
  test("filters orders by status and keeps the response order and input intact", () => {
    const orders = Object.freeze([
      Object.freeze({ id: "paid-2", status: "PAID" }),
      Object.freeze({ id: "new-1", status: "NEW" }),
      Object.freeze({ id: "cancelled-1", status: "CANCELLED" }),
      Object.freeze({ id: "paid-1", status: "PAID" }),
      Object.freeze({ id: "unknown-1", status: "UNSUPPORTED" }),
    ]);

    assert.deepEqual(presentOrders(orders, "PAID"), {
      rows: [
        { id: "paid-2", status: "PAID", label: "Оплачен" },
        { id: "paid-1", status: "PAID", label: "Оплачен" },
      ],
      emptyMessage: null,
    });
    assert.deepEqual(presentOrders(orders).rows.map(({ id }) => id),
      ["paid-2", "new-1", "cancelled-1", "paid-1"]);
    assert.deepEqual(presentOrders(orders, "CANCELLED").rows,
      [{ id: "cancelled-1", status: "CANCELLED", label: "Отменён" }]);
    assert.throws(() => presentOrders(orders, "MISSING"), RangeError);
  });

  test("shows distinct empty states for no orders and no filter matches", () => {
    assert.deepEqual(presentOrders([]), { rows: [], emptyMessage: "Заказов пока нет." });
    assert.deepEqual(presentOrders([{ id: "new-1", status: "NEW" }], "PAID"),
      { rows: [], emptyMessage: "Нет заказов с выбранным статусом." });

    const container = fakeContainer();
    renderOrderList(container, [{ id: "new-1", status: "NEW" }], "PAID");
    assert.equal(container.children.length, 1);
    assert.equal(container.children[0].tagName, "p");
    assert.equal(container.children[0].textContent, "Нет заказов с выбранным статусом.");
  });

  test("renders markup-shaped order IDs as plain text and replaces stale rows", () => {
    const id = '<img src=x onerror="alert(1)">';
    const container = fakeContainer();
    container.append(new FakeElement("stale"));
    renderOrderList(container, [{ id, status: "NEW" }]);

    assert.deepEqual(container.children.map((child) => child.tagName), ["ul"]);
    const list = container.children[0];
    assert.deepEqual(list.children.map((child) => child.tagName), ["li"]);
    assert.deepEqual(list.children[0].children.map((child) => [child.tagName, child.textContent]),
      [["span", id], ["span", " · Новый"]]);
  });
});

class FakeElement {
  constructor(tagName) {
    this.tagName = tagName;
    this.children = [];
    this.textContent = "";
  }

  setAttribute(name, value) {
    this.attributes ??= new Map();
    this.attributes.set(name, value);
  }

  set innerHTML(_) {
    assert.fail("Order rendering must not parse HTML");
  }

  insertAdjacentHTML() {
    assert.fail("Order rendering must not parse HTML");
  }

  append(...children) {
    this.children.push(...children);
  }

  replaceChildren(...children) {
    this.children = children;
  }
}

function fakeContainer() {
  const container = new FakeElement("section");
  container.ownerDocument = { createElement: (tagName) => new FakeElement(tagName) };
  return container;
}
