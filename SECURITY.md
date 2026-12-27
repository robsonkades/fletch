# Fletch security

## Reporting a vulnerability

Email [robsonkades@outlook.com](mailto:robsonkades@outlook.com) with the subject
**Fletch security report**. Keep the details and any reproducer out of public
issues, pull requests and comments.

To help the maintainer reproduce the problem, include what you can.

- Identify the Fletch version or commit, JDK version and affected API.
- Describe the expected behavior, what happened and the impact on an application.
- Provide a minimal example using synthetic data. For XML input, include the
  encoding, input type, limits and namespace policy if relevant.

Remove credentials, customer data and private document contents from examples,
logs and exception messages. For ordinary bugs, follow the
[contribution guide](CONTRIBUTING.md#reporting-bugs-and-proposing-changes).

## Before deployment

- **Choose what to check.** `Xml.extract` reads selected content. If the entire
  document must be well-formed, [validate it first](docs/validation.md#validate-an-order)
  with `Xml.validate`, then extract from the same unchanged bytes.
- **Bound untrusted input.** Review the [resource limits](docs/validation.md#resource-limits)
  for both operations. Extraction uses more permissive defaults than validation.
  Pass `XmlLimits.untrustedInput()` explicitly to extraction when its limits fit
  your workload.
- **Check the data the application will use.** Validation resolves namespaces.
  Extraction matches literal names. Verify required fields, paths and occurrence
  counts. Handle signature verification, authorization and business rules in the
  host application.
- **Defer external writes.** A [streaming callback](docs/validation.md#stream-ownership)
  can run before a later read or conversion fails. Commit changes only after
  all required checks succeed.

Use the [XML security regression suite](XML-SECURITY.md#run-locally) to check
behavior on the JDK you deploy.
