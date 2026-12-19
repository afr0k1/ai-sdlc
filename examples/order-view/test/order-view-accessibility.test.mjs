import { describe, test } from "node:test";
import assert from "node:assert/strict";

import { renderOrderList } from "../src/order-view.mjs";

class Element {
  constructor(tagName, ownerDocument) {
    this.tagName = tagName;
    this.ownerDocument = ownerDocument;
    this.textContent = "";
    this.attributes = new Map();
    this.children = [];
  }

  setAttribute(name, value) {
    this.attributes.set(name, String(value));
  }

  getAttribute(name) {
    return this.attributes.get(name) ?? null;
  }

  append(...children) {
    this.children.push(...children);
  }

  replaceChildren(...children) {
    this.children = children;
  }
}

function createContainer() {
  const document = { createElement: (tagName) => new Element(tagName, document) };
  return document.createElement("section");
}

function assertEmptyStatus(container, message) {
  assert.deepEqual(container.children.map(({ tagName }) => tagName), ["p"]);
  const [paragraph] = container.children;
  assert.equal(paragraph.textContent, message);
  assert.equal(paragraph.getAttribute("role"), "status");
}

describe("OrderViewAccessibility", () => {
  test("announces no orders as a polite status without changing the message", () => {
    const container = createContainer();

    renderOrderList(container, []);

    assertEmptyStatus(container, "Заказов пока нет.");
  });

  test("announces no matches as a polite status without changing the message", () => {
    const container = createContainer();

    renderOrderList(container, [{ id: "new-1", status: "NEW" }], "PAID");

    assertEmptyStatus(container, "Нет заказов с выбранным статусом.");
  });

  test("restores a semantic list after an empty state", () => {
    const container = createContainer();
    renderOrderList(container, []);

    renderOrderList(container, [{ id: "paid-1", status: "PAID" }], "PAID");

    assert.deepEqual(container.children.map(({ tagName }) => tagName), ["ul"]);
    const [list] = container.children;
    assert.equal(list.getAttribute("role"), null);
    assert.deepEqual(list.children.map(({ tagName }) => tagName), ["li"]);
    const [item] = list.children;
    assert.equal(item.getAttribute("role"), null);
    assert.deepEqual(item.children.map(({ tagName, textContent }) => [tagName, textContent]),
      [["span", "paid-1"], ["span", " · Оплачен"]]);
  });
});
