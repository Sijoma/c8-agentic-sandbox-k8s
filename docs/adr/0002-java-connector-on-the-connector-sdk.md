# Keep the connector in Java on the Connector SDK

Status: accepted, 2026-12-13

The connector stays a Java outbound connector on the Camunda Connector SDK, pinned to `8.10.11`, the released line. A Go
job worker was considered: it would reuse Substrate's Go client, but it would rebuild job handling, document references
and the element template, and run as its own workload. M3a needs released Camunda and connectors runtime images, which
the 8.10 line has. Re-pin when a released AI Agent supports the protocol. Revisit the language if a hosted offering runs the
connector as its own workload anyway; the protocol core is small to port.
