# Incremental Code Analysis & Change-Impact Tool

## Goal

Build an explainable command-line tool that answers:

> Which source types could this change affect, why, and which tests should I consider running?

Demonstrate static analysis, graph algorithms, incremental computation, cache invalidation, and regression-test evaluation.

This is a developer-tooling project, not a traditional backend application. No web dashboard or AI feature is required.

The initial Java CLI is implemented. The implementation contract and remaining evaluation roadmap follow the quick start below.

## Build and run

Requirements: JDK 17 or newer and Maven 3.9 or newer. The analyzer accepts Java 17 source syntax and resolves JDK symbols against the JDK running the CLI.

```bash
mvn -B -ntp verify
java -jar target/change-impact.jar --help
```

The build compiles the tool, runs Checkstyle and JUnit tests, performs controlled synthetic experiments, and packages a runnable JAR.

### Run the synthetic demo

From this project's directory:

```bash
java -jar target/change-impact.jar analyze \
  --project examples/demo/before --snapshot target/before.json

java -jar target/change-impact.jar impact \
  --project examples/demo/after --before target/before.json \
  --output target/impact.json

java -jar target/change-impact.jar select-tests \
  --project examples/demo/after --impact target/impact.json \
  --mapping examples/demo/after/test-mapping.json

java -jar target/change-impact.jar verify-incremental \
  --project examples/demo/after
```

Expected result: `demo.Utility` is directly modified, `demo.Service` is potentially affected through its reference to the utility, and `demo.ServiceTest` is recommended. `demo.Independent` is unaffected. Incremental verification reports `Equivalent: true`.

The `after` fixture deliberately contains a regression: doubling now multiplies by three. To explicitly execute its trusted synthetic tests:

```bash
mvn -f examples/demo/after/pom.xml test
```

That command is expected to fail `ServiceTest`; the analyzer commands themselves do not execute any repository code.

### Analyze another repository

```bash
java -jar target/change-impact.jar analyze \
  --project /path/to/repository --source-root src/main/java \
  --classpath /path/to/dependency.jar --format json \
  --snapshot target/repository-before.json
```

Repeat `--source-root` for non-overlapping roots and `--classpath` for dependency JARs in resolution order. Source roots and mapping paths are repository-relative; CLI input/output paths and relative classpath entries are relative to the invoking directory. Classpath directories and automatic build-model discovery are not supported.

Use `--full` on `analyze` or `impact` to bypass caching. The default cache is `PROJECT/.change-impact/parse-cache.json`; `--cache` overrides it. `impact --after NEW_SNAPSHOT.json` compares two saved snapshots instead of analyzing current sources.

`--format json` emits the versioned command report on stdout. `--output FILE` also saves that JSON report atomically, regardless of stdout format. `analyze --snapshot FILE` saves a bare snapshot, not a command report. The report schema is [report-schema.json](src/main/resources/report-schema.json).

### Compare committed Git revisions

Requires Git with `rev-parse --end-of-options` support and an existing Git working-tree repository:

```bash
java -jar target/change-impact.jar impact \
  --project /path/to/repository --from HEAD~1 --to HEAD \
  --source-root src/main/java --output target/git-impact.json

java -jar target/change-impact.jar select-tests \
  --project /path/to/repository --impact target/git-impact.json \
  --mapping /path/to/test-mapping.json
```

- `--from` and `--to` must be supplied together. Commit hashes, branches, tags, and commit-resolving revision expressions are accepted. Trees, blobs, unknown revisions, and non-repositories are rejected. The required history must already exist locally; shallow clones are not automatically fetched.
- `--project` must be the repository root, not a subdirectory. Source roots are relative to that root and must exist in at least one of the two commit trees. A root absent from one endpoint is treated as empty, preserving whole-root additions and deletions.
- Both revision names are resolved to immutable commit IDs before analysis. Text and JSON reports include the requested names, resolved IDs, `uncommittedIncluded: false`, and the resolution policy.
- **Staged, unstaged, and untracked source changes are excluded.** The adapter reads tree entries and raw blobs using Git plumbing. It never checks out a revision, invokes a repository build, runs tests, or modifies the repository/index. Temporary source copies are removed after use. Symlinks and submodules are not followed and produce explicit incomplete-analysis diagnostics.
- Both endpoints use the running JDK and the same explicitly supplied dependency JARs. Historical Maven/Gradle configuration, JDKs, classpaths, generated sources, and Git content filters are not reconstructed. Resolution inputs remain current explicit inputs, even if their files are tracked or locally modified; the committed-only promise applies to analyzed source.
- Git revision comparisons initially use full analysis of each endpoint and do not publish parse caches. `--cache` is rejected in this mode; `--full` is accepted but does not change it. Aggregate analysis statistics are omitted rather than misrepresenting one endpoint's work.
- `--before`/`--after` snapshot inputs cannot be combined with `--from`/`--to`; the existing snapshot workflow is unchanged.

For Git impact reports, `select-tests` validates source and mapped test paths against the **captured new commit**, not the dirty workspace or a subsequently moved branch. The user-authored mapping JSON and dependency JARs are still explicit current inputs. Test selection retains Git provenance and never executes tests. Earlier snapshot reports continue to use workspace freshness validation.

Invalid revision/repository inputs return exit code 2; failed object/tree reads and timeouts return 1; unsupported constructs or uncertain selection return 3. Failed Git operations expose their operation name, exit code, and stderr instead of silently falling back to another revision.

Exit codes:

| Code | Meaning |
| --- | --- |
| 0 | Requested analysis completed within the supported subset, or test-selection evidence is complete. This is not a safety guarantee. |
| 1 | Analysis, I/O, cache publication, or incremental-equivalence verification failed. |
| 2 | Invalid CLI arguments, snapshots, reports, mappings, source roots, or resolution inputs. |
| 3 | Incomplete analysis or uncertain test selection; inspect diagnostics and full-suite recommendations. |

### Test mappings

```json
{
  "schemaVersion": 1,
  "fullSuite": "mvn test",
  "tests": [
    {
      "test": "com.example.ServiceTest",
      "path": "src/test/java/com/example/ServiceTest.java",
      "types": ["com.example.Service", "com.example.Utility"]
    }
  ]
}
```

Identifiers must be unique; paths must exist within the analyzed repository (or the captured new commit for Git reports). Mapped types must exist in the selected source inventory or be affected identifiers retained from the old snapshot. Selection validates that the source snapshot and resolution inputs still match the impact report, so stale or mismatched reports are rejected. `fullSuite` is a recommendation string, never an executed command.

### Implementation and design

- [SourceAnalyzer](src/main/java/dev/changeimpact/SourceAnalyzer.java) parses source files, builds an in-memory source-type solver, and resolves supported type/member references against source declarations, the running JDK, and configured JARs. It records receiver types, declaring types, inferred return types, reference kinds, and source locations.
- [ImpactAnalysis](src/main/java/dev/changeimpact/ImpactAnalysis.java) compares content-addressed snapshots and performs deterministic multi-source BFS over reverse edges from the old/new graph union. Explanation paths run from the affected type toward a directly changed type.
- [GitSnapshots](src/main/java/dev/changeimpact/GitSnapshots.java) resolves committed revisions, reads NUL-delimited tree entries and batched raw source blobs, and feeds temporary source copies into the same full analyzer. Commit identities remain separate from semantic snapshot identities. No Git checkout or repository execution is needed.
- [ParseCache](src/main/java/dev/changeimpact/ParseCache.java) stores checksummed JavaParser JSON ASTs and parse diagnostics. Compatible unchanged files reuse deserialized ASTs without source parsing; symbol bindings are rebuilt every run. A file lock enforces one cache writer, and publication requires an atomic move. Compatible identical cache contents are not rewritten. Corrupt caches are visibly discarded; filesystem failures are not hidden.
- Configuration fingerprints include normalized source roots, analyzer/parser compatibility, running-JDK release metadata, and ordered JAR paths/content hashes. Cache documents additionally bind to the project path. Source changes conservatively affect every top-level type in the file.
- [TestSelector](src/main/java/dev/changeimpact/TestSelector.java) validates explicit mappings and explains recommendations. Unmapped impact or incomplete analysis produces a full-suite recommendation, not a safe partial selection.

The initial trade-off is simplicity and correct invalidation over minimal resolution work: every supported reference is re-resolved, and selection re-analyzes current sources to reject stale reports. Persistent AST deserialization and cache publication also cost time; parsing fewer files does not guarantee a faster end-to-end run. Full reference analysis avoids cache serialization.

Known boundaries: no runtime call graph, reflection resolution, dependency injection, generated-source discovery, records, local type declarations, package annotations, JPMS, or historical build-model reconstruction. Git comparison is committed-source-only. Documentation-only package-info files are accepted; actual package annotations produce a diagnostic. Source-type graphs are not compiler-validity checks. Changes outside configured roots are not analyzed. Syntax failures, unresolved references, ambiguous wildcard bindings, duplicate types, symlinked sources, and observed unsupported constructs remain visible as diagnostics.

Analysis statistics include a non-semantic `phaseMillis` map for configuration validation/fingerprinting, discovery, content reads/hashing, parsing, AST serialization/deserialization, inventory, symbol resolution, snapshot construction, cache loading, and publication. Absent phases did not run. `elapsedMillis` now includes configuration work; it still excludes CLI argument processing, final report serialization, JVM startup, and exit. Use external process timing for end-to-end comparisons.

### Reproduce evaluation

```bash
mvn -B -ntp -Dtest=ExperimentTest test
```

This writes ignored [benchmark results](target/benchmark-results.json) and [regression results](target/regression-results.json). The experiments run only this project's explicitly authored synthetic fixtures, not arbitrary repositories.

- Benchmarks cover cold full analysis, warm no-change runs, small edits, a highly connected type, additions, deletions, and configuration invalidation. Each scenario has five raw timing samples with full/incremental equivalence checked first. Timings include hashing, resolution, and cache I/O in a warmed JVM, not fresh CLI/JVM startup.
- Regression evaluation runs real JUnit tests against shared-utility and independent-type mutations, compares recommended versus full suites, and reports selected fractions, failures, and runtimes. Deletion and unresolved-reference cases trigger full-suite fallback; compilation failures are reported separately rather than counted as test-detected regressions.
- Seeded edit sequences also compare independently expected graphs, full/incremental impact, and test selection.

These are small controlled experiments, not claims of general selection quality or universal speedups.

### Real-project correctness and fresh-process timing

The opt-in [RealProjectTest](src/test/java/dev/changeimpact/RealProjectTest.java) validates Apache Commons CLI 1.5.0, pinned to commit `e81a871025cd2dd5bc1d3b473c3c495533e7b8f4` under the Apache-2.0 license. The source checkout remains under ignored build output; its license and notice are retained there. No upstream build, test, class, or annotation processor is executed.

Fetch once, then reuse the checkout:

```bash
git clone --depth 1 --branch commons-cli-1.5.0 \
  https://github.com/apache/commons-cli.git target/real-projects/commons-cli-1.5.0
git -C target/real-projects/commons-cli-1.5.0 rev-parse HEAD

mvn -B -ntp verify
mvn -B -ntp -DrealProject=target/real-projects/commons-cli-1.5.0 \
  -Dtest=RealProjectTest test
```

The test verifies the commit and license before making temporary source copies. It needs the current packaged CLI, so run `verify` before the opt-in test. Normal builds skip these two tests and do not fetch external repositories.

Correctness results:

- Baseline: 23 Java files, 22 top-level source types, and 884 reference edges, including multiple locations/kinds for a dependency pair.
- Independently inspected inheritance, constructor/field, generic collection, nested-builder, and member dependencies are asserted, not just compared between two analyzer modes.
- Full/incremental graphs, diagnostics, impact explanations, and test selection match across a content edit, an API signature change, an unresolved addition, a resolving addition, and a deletion.
- Warm analysis parses zero files and reuses 23 cached ASTs. Changed files alone are reparsed; the resolving addition updates references in an unchanged source file.
- The baseline reports three reflective operations in `TypeHandler`; analysis remains incomplete and selection recommends the full suite. Signature/deletion failures add explicit unresolved-reference diagnostics. These cases are not filtered out to inflate correctness or selection claims.
- Evaluation exposed and fixed a false diagnostic for documentation-only package-info files.

Reports:

- [Real-project correctness](target/real-project-correctness.json): baseline snapshot, provenance, manual checks, and edit results.
- [Fresh-process benchmarks](target/real-project-benchmarks.json): raw samples, phase costs, medians, JVM/environment metadata, and packaged-JAR checksum.
- [Pre-optimization benchmarks](target/real-project-benchmarks-before.json): the retained initial timing run from this evaluation. Regenerating it requires the pre-optimization implementation, not merely rerunning the current test.

Fresh-process methodology: five samples per mode, a new JVM for every measured invocation, alternating full/cached execution order, explicit `-Xms64m -Xmx512m`, and equality of semantic outputs checked before results are reported. Wall time includes startup, analysis, JSON stdout, and process exit. Cold cache means no analyzer cache, not cold OS filesystem caches; OS caches and scheduling are uncontrolled.

Observed median wall times on macOS/aarch64, JDK 17.0.15:

| Scenario | Full analysis | Cached analysis | Files parsed by cached mode |
| --- | ---: | ---: | ---: |
| Cold analyzer cache | 936 ms | 1026 ms | 23 |
| Warm, no source changes | 935 ms | 977 ms | 0 |
| One small source edit | 941 ms | 1074 ms | 1 |

The measured warm cache-publication path fell from about 35.7 ms to 2.6 ms after suppressing identical writes. This is a narrow I/O optimization, not a general speedup guarantee: cached analysis still loses to full analysis on this small project. AST loading/deserialization and repeated symbol resolution dominate the remaining costs. Larger projects and additional real repositories remain unevaluated; do not infer universal scalability or test-safety guarantees from this run.

## Practical use case

A developer changes a shared utility class. The tool identifies directly changed source types, follows reverse dependency edges, explains paths to potentially affected types, and recommends tests using explicit mappings.

The result is a review aid, not proof that a change is safe or that unselected tests cannot fail.

## Recommended stack

- Java with JavaParser for syntax analysis and its symbol-solver support for the declared dependency subset.
- An adjacency-list graph implementation using standard data structures.
- picocli for the CLI.
- Jackson with a versioned JSON format for reports and a disposable analysis cache.
- JUnit 5 for unit, integration, and controlled regression experiments.
- Maven for compilation, tests, and packaging; Checkstyle for development checks.
- Git for commit comparisons in repositories that have history.

These choices are declared in [pom.xml](pom.xml). Core graph traversal, snapshot comparison, and cache invalidation are implemented locally; routine parsing, symbol solving, CLI, and JSON work use libraries.

The tool is written in Java and analyzes Java source. It is not a Python analyzer implemented in Java.

Use public repositories with compatible licenses or synthetic fixtures. Do not upload analyzed code to external services or copy employer code into the project.

## 1. Bound the first version

Support:

- Java source files in explicitly configured source roots.
- Conventional packages containing classes, interfaces, and enums at a declared supported Java language level.
- Source-type dependencies from resolved type references and member references, not imports alone.
- A graph node per top-level source type, with nested-type references attributed to their enclosing top-level type.
- Explicitly configured JDK and dependency classpath inputs for symbol resolution.
- Type-level dependencies and reverse-reachable impact.
- Content-based change detection.
- Incremental analysis with a full-analysis reference mode.
- Explicit test-to-type mappings.
- Human-readable and machine-readable reports.

Initially exclude:

- Method-level call graphs and runtime dispatch.
- Reflection, dynamic class loading, and framework-injected dependencies.
- Automatic discovery of every test dependency.
- Annotation processing, generated sources, and unsupported Java language features.
- JPMS module-path resolution and automatic Maven/Gradle project-model discovery.
- Multiple languages, a web service, and an LLM explanation layer.

Do not build or execute an analyzed repository to discover its classpath or generated sources. Require explicit resolution inputs for the first version.

Document unsupported constructs and expose uncertainty in the report. A bounded, correct implementation is better than an apparently comprehensive analyzer with hidden gaps.

## 2. Define the analysis contract

Record before implementation:

- Source-root, package, classpath, JDK, and Java language-level rules.
- Fully qualified top-level type identifiers and repository-relative source paths.
- Treatment of multiple top-level types in one file and ownership of nested types.
- Dependency-edge direction.
- Supported reference kinds, including inheritance, field/parameter/return types, generic types, annotations, object creation, and member access.
- Treatment of JDK and third-party dependencies outside the source graph.
- Diagnostics for unresolved or ambiguous references, missing classpath entries, and syntax errors.
- What constitutes a changed source type.
- Test-mapping format and selection policy.
- Cache format and compatibility rules.
- Exit codes and degraded-analysis behavior.

For the initial graph, an edge `A -> B` means source type A has a supported static reference to source type B. For resolved member references, include the declaring type when it belongs to the analyzed source inventory. Normalize nested targets to their enclosing top-level type. Impact follows reverse edges from changed types.

An import declaration is resolution context, not sufficient evidence of a dependency. Resolve same-package references, fully qualified names, and static member references as well as imported names.

Treat references in conditional or unreachable code conservatively. Explain that static edges may overestimate runtime impact and do not model runtime dispatch.

Do not use client timestamps or file modification time alone to establish unchanged content.

## 3. Implement full dependency analysis first

1. Discover supported files within configured source roots.
2. Build a source-type inventory.
3. Parse each file and collect declarations and supported references with source locations and enclosing-type context.
4. Resolve references against that inventory, the configured JDK, and the dependency classpath.
5. Construct forward and reverse dependency graphs.
6. Produce deterministic, sorted output and explicit diagnostics.

Correctness cases include:

- Explicit imports, wildcard imports, and static imports.
- Same-package references and fully qualified type names.
- Inheritance, interfaces, annotations, and generic type references.
- Member references whose declaring type differs from the receiver type.
- Multiple top-level types per file and nested types.
- Circular type dependencies.
- Duplicate fully qualified type identifiers across source roots.
- Unresolved symbols, ambiguous references, and missing dependencies.
- Files with invalid syntax.

Do not infer a precise dependency from an import or identifier spelling alone. Preserve resolution ambiguity rather than inventing a precise edge.

Do not load or execute analyzed classes to discover their dependencies.

## 4. Establish change detection

Begin with two explicit source snapshots or a previous manifest plus the current workspace. This makes synthetic tests possible without Git history.

The implemented Git adapter compares two named committed revisions and explicitly excludes uncommitted source changes. Snapshot inputs remain available for workspaces without Git history.

Classify:

- Added source types.
- Modified source types.
- Deleted source types.
- Renamed paths, conservatively treated as deletion plus addition initially.
- Source-root, classpath, JDK, language-level, or analyzer-configuration changes.

Hash file content and save snapshot identities. Conservatively mark all top-level types in a modified file as changed; compare old and new inventories to retain added and deleted identifiers. Include both endpoints of a rename in impact analysis, even when the fully qualified type identifier is unchanged.

Fingerprint resolution inputs as well as source content. A changed classpath or JDK must not be treated as an unchanged analysis environment.

Validate requested revisions and reject failed Git operations explicitly. Do not silently compare the wrong revisions or assume the current directory is a Git repository.

## 5. Compute explainable impact

- Start with directly changed source-type identifiers.
- Traverse reverse dependencies to find transitive dependents.
- Handle cycles without repeated traversal.
- Retain a dependency path explaining each affected type.
- Distinguish directly changed types from potentially affected types.

Use both old and new graphs when comparing snapshots, such as a conservative union, so deleted types and removed dependency edges do not disappear from consideration.

State which graph policy is used. A conservative union can increase false positives; measure and document that trade-off.

Retain old identifiers and paths in deletion reports. Do not drop deleted code simply because it no longer appears in the current inventory.

## 6. Add incremental analysis and cache invalidation

Only after full analysis is tested:

- Cache content hashes, reusable parsed source models, type identities, and diagnostics.
- Reparse changed files and reuse compatible unchanged parse results.
- Rebuild or update dependency resolution and graph edges.
- Remove stale nodes and edges.
- Version the cache and bind it to source roots, configuration, classpath/JDK fingerprints, Java language level, and analyzer/parser compatibility.

Separate parsing from symbol resolution. Adding or deleting a type, changing a member signature or inheritance relationship, or changing the classpath can affect resolution in unchanged files.

For the initial implementation, re-resolve all supported references after any source or resolution-input change, even when the type inventory is unchanged. Reuse only compatible parse results, not stale symbol bindings. This is simpler and safer than a prematurely clever resolver cache.

Configuration changes must trigger the appropriate full invalidation. Cache output from one project must not contaminate another project.

Publish cache updates atomically and avoid concurrent writes, initially by allowing one writer. A corrupt cache may be discarded with a visible diagnostic and full recomputation; it must not produce a success-shaped incomplete report.

Define the central invariant:

> Under the same inputs and supported semantics, incremental and full analysis produce identical graphs, diagnostics, impact sets, and test selections.

Compare semantic outputs, excluding timing and cache-hit metadata.

## 7. Recommend tests using explicit mappings

Start with a user-authored mapping from test files or JUnit test identifiers to fully qualified source types they exercise.

- Validate mappings and referenced paths.
- Select tests whose mapped types intersect the impact set.
- Explain the mapping and dependency path behind each recommendation.
- Report affected types without known test mappings.
- Preserve deterministic output suitable for CI.

Unmapped types do not imply that no tests are needed.

On unresolved references, missing resolution inputs, unsupported constructs, or incomplete mappings relevant to the change, mark selection as uncertain and recommend the configured full suite. If relevance cannot be established, remain conservative. Do not label a partial selection as safe.

The initial tool should recommend tests, not execute them automatically. Running tests executes repository code and should require an explicit action in a trusted environment.

Keep any later coverage-derived mapping separate from the static graph; observed coverage is not a complete dependency specification.

## 8. Design a small CLI and report

Implemented commands:

- `analyze`: build or update the current dependency analysis.
- `impact`: compare snapshots and explain potentially affected types.
- `select-tests`: apply explicit mappings to an impact report.
- `verify-incremental`: compare cached and full-analysis results.

Reports should include:

- Snapshot identities and configuration fingerprint.
- Changed and potentially affected source types.
- Explanation paths with reference source locations and dependency kinds.
- Selected tests and mapping reasons.
- Unmapped impact, unresolved references, and missing resolution inputs.
- Analysis completeness and full-suite recommendation.
- Cache hits, files parsed, and elapsed time.

Provide a versioned JSON schema plus a concise text report. Do not describe static reachability as a probability of failure.

Define exit codes separately for invalid inputs, failed analysis, and incomplete test-selection evidence. Keep limitations visible in both output formats.

## 9. Prove correctness with focused tests

Use small fixtures whose expected relationships can be inspected directly.

Test:

1. Explicit, wildcard, and static imports; same-package and fully qualified references.
2. Type and member resolution, including unused imports that must not create edges.
3. Cycles and multiple explanation paths.
4. Changes propagating through several dependency levels.
5. Removed references and deleted types using old/new graph semantics.
6. Type additions, member-signature changes, and inheritance changes that affect resolution in unchanged files.
7. Renames and source-root changes.
8. Content changes with unchanged modification times.
9. Syntax errors, ambiguous symbols, and missing classpath entries producing explicit diagnostics.
10. Missing or invalid test mappings.
11. Corrupt and incompatible caches.
12. Incremental/full equivalence over sequences of edits.
13. Stable machine-readable output and documented CLI exit codes.
14. Multiple top-level types, nested types, duplicate type identifiers, and classpath/JDK changes.

Include randomized, seeded edit sequences to supplement hand-written cases. Compare against independently specified expected graphs as well as the full implementation; two modes sharing a bug can agree.

Run compilation, Checkstyle, and tests in CI. No GPU or model download should be required.

## 10. Evaluate test recommendations

Create controlled code changes with known regressions. Run the full suite as the reference and compare it with the recommended selection.

Report:

- Detection rate among regressions detected by the full suite.
- Regressions missed by the selected tests.
- Fraction of tests selected.
- Selected-suite versus full-suite runtime.
- Cases requiring conservative full-suite execution.

Include changes involving shared utilities, independent modules, deletions, and unresolved behavior.

Do not claim high selection quality by counting only changes your analyzer handles successfully. Keep unsupported cases visible.

Passing all selected tests is not proof that a change is safe. The full suite itself can also lack coverage.

## 11. Benchmark incremental performance

Compare:

- Cold full analysis.
- Warm analysis with no changes.
- Small content edits.
- Changes to highly connected types.
- Type additions/deletions and resolution-input or configuration changes.

Record project size, edge count, change size, hardware, JDK and parser versions, JVM options, classpath, cache state, run count, and timing variability. State whether measurements include JVM startup and distinguish fresh-process CLI runs from warmed-JVM runs.

Check output equivalence before reporting speedups. Distinguish parsing savings from end-to-end runtime improvements; hashing and symbol re-resolution still cost time. Include any parsing performed internally by the symbol solver when measuring parse reuse.

Use synthetic repositories first, then compatible public projects. Do not invent performance targets or claim universal scalability from one repository.

## Final deliverables

- A working packaged Java CLI with documented JDK requirements and invocation.
- Documented supported Java/reference-resolution semantics and classpath configuration.
- Full and incremental analysis modes.
- Explainable impact reports and explicit test mappings.
- Correctness fixtures, cache-invalidation tests, and controlled regression results.
- CI with compilation, Checkstyle, and tests.
- Reproducible benchmarks.
- A short design document explaining algorithms, guarantees, alternatives, and limitations.
- A demo showing a change, its impact paths, test recommendations, and full-analysis verification.
- A project summary explaining personal contributions.

Keep analyzed source copies, caches, temporary snapshots, and generated benchmark data out of source control unless intentionally included as licensed fixtures.

## Definition of done

The project is complete when the CLI correctly analyzes its declared Java dependency subset, incremental results match full analysis across tested edit sequences, impact is explainable, uncertain test selection is explicit, and benchmarks can be reproduced.

Do not claim complete runtime dependency analysis or guaranteed regression prevention.

## Suggested execution order

1. Supported Java semantics, fixtures, source-type inventory, and full dependency analysis.
2. Snapshot comparison and reverse-reachable impact.
3. Cached parsing and correctness-preserving invalidation.
4. Explicit test mappings and explainable CLI reports.
5. Incremental equivalence and controlled regression experiments.
6. CI, public-project benchmarks, and final documentation.

## Optional extensions

Only after the core tool is verified:

- Coverage-derived test mappings, with their limitations stated.
- A GitHub Actions integration.
- A small, independently evaluated method-level analysis.
- Additional Java language features or explicitly configured generated-source support.
- Maven/Gradle project-model or JPMS support with clearly specified resolution rules.

Do not begin with multi-language support, an AI code reviewer, a dashboard, or an arbitrary repository-execution service.
