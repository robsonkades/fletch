[Fletch](README.md) / Contributor guide

# Contributing to Fletch

Bug reports, documentation fixes, reproducible examples and code changes are
welcome. Please read the [code of conduct](CODE_OF_CONDUCT.md) before participating.
The [working example](README.md#quick-start) and [architecture guide](docs/architecture.md)
are good places to start.

## Reporting bugs and proposing changes

Search [existing issues](https://github.com/robsonkades/fletch/issues) for related
work. Add a reproduction or test case to a matching issue, or
[open a new issue](https://github.com/robsonkades/fletch/issues/new) for a
non-sensitive bug, feature request or documentation problem.

For a bug, include a minimal XML sample, the extractor or mapping, expected and
actual results, Fletch version or commit, JDK, operating system, input type and
encoding. Remove credentials and private data from samples, exceptions and logs.

Small fixes can go straight to a [pull request](#pull-requests). For changes to
the public API, cursor behavior, stream ownership or validation defaults, describe
the use case in an issue first so others can help identify compatibility risks.

### Private reports

For suspected vulnerabilities, use the [private security contact](#reporting-security-issues).
For conduct concerns, use the [private reporting instructions](CODE_OF_CONDUCT.md#reporting-a-concern).

## Build from source

Use JDK 17 or later and Maven. Clone your fork and create a branch from the
latest `master`. Run commands from the repository root. Quoted Maven properties
work in Bash and PowerShell.

| Location | What it builds or contains |
| --- | --- |
| [Root POM](pom.xml) | Standalone core targeting Java 17 |
| [Core sources](src/main/java/io/github/robsonkades/fletch) | Runtime, public API and Javadoc |
| [Core tests](src/test/java/io/github/robsonkades/fletch) | Regression tests, differential checks and JMH workloads |
| [Fixtures](src/test/resources/fixtures) | XML samples, including byte-sensitive test data |
| [Codegen reactor](codegen/pom.xml) | Core, [generator](codegen/generator) and [example consumer](codegen/example) |
| [Workflows](.github/workflows) | Build matrix and release automation |

To create a local core JAR, including features that have not shipped, run the
following command. This also runs core tests and generates the source and Javadoc JARs.

```sh
mvn -B -ntp verify '-Dgpg.skip=true'
```

The current POM produces `target/fletch-1.6.0-SNAPSHOT.jar`. This checkout has
[changes beyond the published JAR](docs/architecture.md#version-availability).
To try the [per-record example](docs/mappings.md#read-each-record-with-a-cursor),
save `RecordExample.java` in the repository root and use the local classes.

```sh
java --class-path target/classes RecordExample.java
```

The example prints `7`. The `verify` goal leaves your Maven repository's
published dependency untouched. Keep any measurements
outside build directories before running Maven `clean`.

## Implementation and documentation

- Keep the Java 17 target and the core free of runtime dependencies. Follow
  [EditorConfig](.editorconfig) and the surrounding Java style.
- Document public types and methods in English Javadoc. Include null behavior,
  input ownership, callback lifetime, resource limits and relevant exceptions.
- Preserve cursor consumption and replay order, group boundaries, stream
  ownership, session recovery and thread confinement. Distinguish blank text,
  whitespace-only attributes and explicit null conversions. See
  [conversion contracts](docs/extraction.md#custom-conversions).
- Add focused tests in the module's `src/test/java`. Check observable results,
  including boundary values, malformed content and failure recovery.
- When changing the API, update the relevant [guide](README.md#guides),
  Javadoc and [availability table](docs/architecture.md#version-availability).
  Mark source-only behavior until a release containing it is published.

## Verification

Run the complete reactor before submitting a code change.

```sh
mvn -B -ntp -f codegen/pom.xml verify '-Dgpg.skip=true'
```

This runs core tests, generates the example sources and tests both generator
and consumer. Local verification skips signing. The [Build workflow](.github/workflows/maven.yml)
runs this reactor on JDK 17, 21 and 25. Its Java 17 job also synchronizes
the POMs to `0.0.0-ci` and rebuilds without publishing.

Useful checks while iterating include the following.

```sh
mvn -B -ntp '-Dtest=XmlCursorTest,XmlMappingTest' test
mvn -B -ntp '-Dtest=XmlValidationTest,XmlSecurityTestSuite' test
mvn -B -ntp '-Dtest=XmlElementXmlTest,XmlStreamingBindingTest' test
```

For offline checks and scale settings, see the [XML security guide](XML-SECURITY.md).
For a generator change, also run the [standalone consumer](codegen/README.md#run-the-example).

**If `NfeCodegenTest.originalFixtureIsUnchanged` fails**, inspect
`git diff -- src/test/resources/fixtures/invoice`. The example checks the
original length and digest. Pretty-printing, line endings or a trailing newline
can change those bytes. Preserve intentional local edits and reproduce in a
separate checkout before changing the baseline.

## Documentation checks

Generate the public core Javadoc with Maven.

```sh
mvn -B -ntp javadoc:javadoc
```

Open `target/site/apidocs/index.html`. The attached Javadoc JAR produced
by `verify` uses pages under `target/apidocs`.

For a combined check of package-visible members, the generator, the example
and generated classes, first run `mvn -B -ntp -f codegen/pom.xml compile`.
Then use a JDK with Javadoc and the following command for your shell.

**PowerShell**

```powershell
$roots = 'src/main/java', 'codegen/generator/src/main/java', 'codegen/example/src/main/java', 'codegen/example/target/generated-sources/fletch'
$files = (Get-ChildItem -Path $roots -Recurse -File -Filter '*.java').FullName
javadoc --release 17 -encoding UTF-8 -quiet -Werror -Xdoclint:all -package -d target/site/fletch $files
```

**Bash**

```sh
find src/main/java codegen/generator/src/main/java codegen/example/src/main/java codegen/example/target/generated-sources/fletch -name '*.java' > target/fletch-sources.txt
javadoc --release 17 -encoding UTF-8 -quiet -Werror -Xdoclint:all -package -d target/site/fletch @target/fletch-sources.txt
```

Open `target/site/fletch/index.html`. Check local Markdown links, heading
anchors and workflow references. Compile examples with `javac --release 17`
and run them against the documented artifact. Use the published JAR for
release examples and the checkout for explicitly marked source features.

### Performance changes

Follow the [benchmark guide](docs/benchmarks.md). Record baseline and candidate
commits, JVM and workload settings, raw JMH results, independent forks and
allocation per operation. Verify equivalent output outside timing. Report
uncertainty and regressions alongside gains. Attach evidence to the PR or
retain it as a CI artifact.

## Pull requests

Target `master` and use the [pull request template](.github/PULL_REQUEST_TEMPLATE.md).
Link any related issue, explain the behavior change and describe any steps users
need to take when upgrading.

For code changes, include the [verification results](#verification) and describe
any checks you skipped or found inconclusive. For documentation-only changes,
preview the affected pages and follow the links. Run any examples you changed.

Review the diff for unrelated edits, generated output, local artifacts and
sensitive data. Keep release tags and publishing steps separate from contribution
builds.

## Publishing snapshots

[Publish snapshot](.github/workflows/snapshot.yml) runs on pushes to `master`
in `robsonkades/fletch`. Maintainers can also dispatch it on `master`. Keep
all four POMs on the same `X.Y.Z-SNAPSHOT` version between releases.

Enable [snapshots for the namespace](https://central.sonatype.org/publish/publish-portal-snapshots/)
`io.github.robsonkades` in Central Portal. Set `CENTRAL_USERNAME` and
`CENTRAL_PASSWORD` to the two parts of a Central user token in GitHub Actions
secrets available to the snapshot job.

The workflow verifies the entire reactor on Java 17. A second runner deploys
the verified core POM, binary, sources and Javadoc to
`https://central.sonatype.com/repository/maven-snapshots/`. The generator and
example stay source-only. A snapshot can change with each push. Use a stable
version for reproducible builds.

## Preparing a release

[Prepare release](.github/workflows/release.yml) runs manually on an existing
stable tag. For example, `v1.6.0` matches a root POM at `1.6.0-SNAPSHOT` or
`1.6.0`. The workflow sets the stable version and SCM tag in its workspace
only. It leaves the branch, tag and tracked POMs untouched.

Configure the GitHub environment `release` to allow protected release tags
matching `v*` and require the appropriate reviewers. Make the Central token
available to that environment. Store the armored private key in
`MAVEN_GPG_PRIVATE_KEY` (or `MAVEN_GPG_KEY`) and its passphrase in
`MAVEN_GPG_PASSPHRASE`. Keep signing secrets scoped to the release environment.

To rehearse version synchronization, use a disposable checkout. This command
**edits all four POMs** and disables backup files. It mirrors the CI rehearsal.

```sh
mvn -B -ntp -f codegen/pom.xml org.codehaus.mojo:versions-maven-plugin:2.22.0:set '-DprocessAllModules=true' '-DnewVersion=0.0.0-ci' '-DgenerateBackupPoms=false'
mvn -B -ntp -f codegen/pom.xml verify '-Dgpg.skip=true'
```

### Publication

1. Check the build for the intended commit on `master`. Create and push an
   annotated tag for that commit after confirming the version is available.
2. Dispatch the workflow on that tag. For the example above, use
   `gh workflow run release.yml --ref v1.6.0`. The read-only job verifies all
   modules on Java 17 and records a [digest](.github/scripts/release-digest.sh)
   of the four POMs and three core JARs in the run summary.
3. Review the commit and approve the `release` job. It checks for a moved tag
   or an existing GitHub release or draft, verifies the digest on a fresh runner,
   [signs the files](.github/scripts/sign-release.sh) and
   [submits the bundle](.github/scripts/publish-central.sh) for validation.
4. Match the deployment ID in the summary with the entry in
   [Central Portal](https://central.sonatype.com/publishing/deployments).
   Review the validated deployment and publish it manually. Once the artifacts
   are available, review and publish the GitHub draft. It includes generated
   notes, the three JARs, their signatures and `SHA256SUMS`.
5. Advance the four POMs together to the next development snapshot. Update
   the README coordinates, JAR and Javadoc URLs, version table and source-only
   labels to reflect the published release.

If a run stops after upload, check the deployment in Central Portal and the
GitHub drafts before retrying. If validation succeeded, finish the existing
deployment and draft. If the draft is missing, use the verified files from
that run and check them against the deployment before recreating it. See the
[Central Portal publishing API](https://central.sonatype.org/publish/publish-portal-api/).

## Reporting security issues

Email [robsonkades@outlook.com](mailto:robsonkades@outlook.com) with the subject
**Fletch security report**. Follow the [security policy](SECURITY.md#reporting-a-vulnerability)
when preparing a reproduction. Keep sensitive examples out of public issues,
pull requests and test fixtures.
