import assert from "node:assert/strict";
import { closeSync, constants, fstatSync, openSync, readSync } from "node:fs";
import { describe, test } from "node:test";

import { presentOrders, renderOrderList } from "../order-view/src/order-view.mjs";

const MAX_WIRE_BYTES = 16_384;
const literalId = "order-30-雪<script>";
const expectedAll = [
  { id: "order-10", status: "NEW" },
  { id: "order-20", status: "PAID" },
  { id: literalId, status: "PAID" },
];
const statuses = new Set(["NEW", "PAID", "CANCELLED"]);

function readWireResponse() {
  const file = process.env.DEVFLOW_ORDER_WIRE_JSON;
  assert(file, "DEVFLOW_ORDER_WIRE_JSON must point to the JVM response");
  const fd = openSync(file, constants.O_RDONLY | constants.O_NONBLOCK | constants.O_NOFOLLOW);
  try {
    const stat = fstatSync(fd);
    assert(stat.isFile() && stat.size > 0 && stat.size <= MAX_WIRE_BYTES,
      "The JVM response must be a non-empty, bounded regular file");
    const buffer = Buffer.alloc(MAX_WIRE_BYTES + 1);
    let used = 0;
    while (used < buffer.length) {
      const count = readSync(fd, buffer, used, buffer.length - used, null);
      if (count === 0) break;
      used += count;
    }
    assert(used > 0 && used <= MAX_WIRE_BYTES, "The JVM response exceeded its wire size limit");
    return JSON.parse(new TextDecoder("utf-8", { fatal: true }).decode(buffer.subarray(0, used)));
  } finally {
    closeSync(fd);
  }
}

function keysOf(value) {
  assert(value && typeof value === "object" && !Array.isArray(value), "Expected a JSON object");
  return Object.keys(value).sort();
}

function projections(rows) {
  return rows.map(({ id, status }) => ({ id, status }));
}

function fakeContainer() {
  class Element {
    constructor(tagName) {
      this.tagName = tagName;
      this.children = [];
      this.textContent = "";
    }
    setAttribute() {} // The typed candidate may assign the empty-state ARIA role.
    set innerHTML(_) { assert.fail("Order IDs must never be parsed as HTML"); }
    insertAdjacentHTML() { assert.fail("Order IDs must never be parsed as HTML"); }
    append(...children) { this.children.push(...children); }
    replaceChildren(...children) { this.children = children; }
  }
  const container = new Element("section");
  container.ownerDocument = { createElement: (tagName) => new Element(tagName) };
  return container;
}

describe("OrderWireContract", () => {
  test("accepts only versioned order projections for the current customer", () => {
    const wire = readWireResponse();
    assert.deepEqual(keysOf(wire), ["all", "empty", "paid", "version"]);
    assert.equal(wire.version, 1);
    for (const list of [wire.all, wire.paid, wire.empty]) {
      assert(Array.isArray(list), "Order projections must be arrays");
      for (const row of list) {
        assert.deepEqual(keysOf(row), ["id", "status"], "The JVM must not expose customerId or other internal fields");
        assert(typeof row.id === "string" && row.id.trim(), "Order IDs are non-empty strings");
        assert(statuses.has(row.status), "The JVM must use standardized order status values");
      }
    }
    assert.deepEqual(wire.all, expectedAll, "The JVM must return all and only the authorized orders in ID order");
    assert.deepEqual(wire.paid, expectedAll.slice(1), "The JVM PAID projection must filter the same authorized orders");
    assert.deepEqual(wire.empty, [], "Foreign CANCELLED orders must not appear in the authorized response");
  });

  test("presents the JVM order unchanged and agrees with its status filter", () => {
    const wire = readWireResponse();
    const snapshot = structuredClone(wire);
    for (const order of wire.all) Object.freeze(order);
    Object.freeze(wire.all);
    const all = presentOrders(wire.all);
    assert.deepEqual(projections(all.rows), wire.all, "Presentation must preserve response order and status");
    assert.equal(all.emptyMessage, null);
    assert.deepEqual(projections(presentOrders(wire.all, "PAID").rows), wire.paid);
    assert.deepEqual(presentOrders(wire.paid), presentOrders(wire.all, "PAID"));
    assert.deepEqual(wire, snapshot, "The client must not mutate the wire response");
  });

  test("renders JVM IDs literally and replaces the list with the correct empty states", () => {
    const wire = readWireResponse();
    const container = fakeContainer();

    renderOrderList(container, wire.all);
    assert.deepEqual(container.children.map(({ tagName }) => tagName), ["ul"]);
    const rows = container.children[0].children;
    assert.deepEqual(rows.map(({ tagName }) => tagName), wire.all.map(() => "li"));
    assert.deepEqual(rows.map((row) => row.children[0].textContent), wire.all.map(({ id }) => id));
    const renderedLiteral = rows.find((row) => row.children[0].textContent === literalId)?.children[0];
    assert(renderedLiteral, "The non-ASCII, markup-like order ID must remain visible");
    assert.equal(renderedLiteral.tagName, "span");
    assert.deepEqual(renderedLiteral.children, []);

    const noMatches = { rows: [], emptyMessage: "Нет заказов с выбранным статусом." };
    assert.deepEqual(presentOrders(wire.all, "CANCELLED"), noMatches);
    assert.deepEqual(presentOrders(wire.empty, "CANCELLED"), noMatches);
    renderOrderList(container, wire.empty, "CANCELLED");
    assert.deepEqual(container.children.map(({ tagName, textContent }) => [tagName, textContent]),
      [["p", noMatches.emptyMessage]]);
    renderOrderList(container, wire.empty);
    assert.deepEqual(container.children.map(({ tagName, textContent }) => [tagName, textContent]),
      [["p", "Заказов пока нет."]]);
  });
});
