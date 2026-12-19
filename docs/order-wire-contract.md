# Order wire contract (pilot, v1)

The full-stack check feeds actual candidate Java output to the actual candidate
order-view functions. The trusted `examples/order-contract/OrderResponseProbe.java`
uses a fixed synthetic dataset, calls `OrderFilter.filter` three times, and writes
one UTF-8 JSON object to stdout using Jackson. It takes no arguments and does not
read production data or contact a service. This probe defines a pilot contract,
not a new production endpoint.

The envelope has exactly four keys. Object key order is not significant.

| Key | Type | Meaning |
| --- | --- | --- |
| `version` | integer (exactly `1`) | Contract version |
| `all` | array of rows | All orders visible to the current customer |
| `paid` | array of rows | Only that customer's `PAID` orders |
| `empty` | array of rows | Same customer filtered by `CANCELLED`; intentionally empty in this fixture |

Each row has exactly `id` (nonempty string) and `status` (one of `NEW`, `PAID`,
`CANCELLED`). There is no customer/account identifier on the wire, and the
arrays must never contain a different customer's order IDs. Invalid or
unexpected rows are contract failures; the producer does not repair filtering
or sorting errors in a candidate and the consumer must not mask them.

For the approved ascending-by-ID pilot, `all` is
`order-10` (`NEW`), `order-20` (`PAID`), `order-30-雪<script>` (`PAID`)
in that order, and `paid` is the same ordered pair of paid rows. The cancelled
row in the seed belongs to another customer and must not enter `empty`.
The last paid ID is intentionally Unicode and markup-shaped. JSON decoding and
presentation must preserve it literally; DOM rendering must use text, never
interpret it as markup. The empty view must retain its accessible status
announcement. Both behavior checks are based on the same candidate as the
producer, rather than a handwritten frontend-only sample.

CI runs this contract against the accepted two-file fullstack candidate using independent offline JVM and Node containers. The payload is actual JVM serialization, not a prewritten browser fixture. Its report is an additional integration check; it does not replace the per-lane evidence matrix.
