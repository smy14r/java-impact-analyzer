# Java Impact Analyzer

A Java command-line tool for understanding code changes, tracing affected dependencies, and recommending relevant tests.

> Which source types could this change affect, why, and which tests should I consider running?

## What we built

- **Dependency analysis:** resolves supported Java type and member references and builds a source-type dependency graph.
- **Change detection:** identifies added, modified, and deleted types using content-addressed snapshots.
- **Git revision comparison:** compares committed revisions and records their immutable commit IDs.
- **Explainable impact:** traces reverse dependencies and reports the path from each affected type to a changed type, with reference locations.
- **Incremental parsing:** reuses compatible cached ASTs and reparses changed files while refreshing symbol resolution.
- **Test recommendations:** connects affected types to explicit test mappings and explains each recommendation.
- **Full-analysis verification:** checks that incremental and full analysis produce equivalent semantic results.
- **Developer-friendly output:** provides readable text, versioned JSON reports, diagnostics, and documented exit codes.
- **Build and CI:** includes Maven packaging, Checkstyle, JUnit tests, synthetic experiments, and a GitHub Actions workflow.

## Why it is useful

- **Understand the reach of a change:** see which dependent types deserve attention during review.
- **See the reasoning:** follow concrete dependency paths instead of receiving an unexplained affected-file list.
- **Focus test planning:** use mapped test recommendations alongside your existing test workflow.
- **Compare reproducible inputs:** committed-revision reports remain tied to the captured commits even when the working tree or branches change.
- **Reuse parsing work:** unchanged files reuse cached ASTs, with full-analysis equivalence checked in tests.
- **Keep analysis and execution separate:** inspect source and generate recommendations independently of build and test commands.

## Build and run

Requirements: JDK 17 or newer, Maven 3.9 or newer, and Git for committed-revision comparisons. The analyzer accepts Java 17 source syntax and resolves JDK symbols against the JDK running the CLI.

```bash
mvn -B -ntp verify
java -jar target/change-impact.jar --help
```

The build compiles the tool, runs Checkstyle and JUnit tests, performs controlled synthetic experiments, and packages a runnable JAR.

### Commands

| Command | Purpose |
| --- | --- |
| `analyze` | Build a source-type dependency graph and save a snapshot. |
| `impact` | Compare snapshots or Git revisions and explain affected types. |
| `select-tests` | Recommend tests using an impact report and explicit mappings. |
| `verify-incremental` | Compare cached and full-analysis results. |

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

The demo shows:

- Directly changed type: `demo.Utility`.
- Impact path: `demo.Service -> demo.Utility`.
- Recommended test: `demo.ServiceTest`.
- Unaffected type: `demo.Independent`.
- Incremental verification: `Equivalent: true`.

The `after` fixture deliberately changes doubling to multiplication by three. Run its JUnit tests separately to demonstrate the regression:

```bash
mvn -f examples/demo/after/pom.xml test
```

`ServiceTest` is expected to fail, connecting the impact recommendation to an actual regression in the controlled fixture.

### Analyze another repository

```bash
java -jar target/change-impact.jar analyze \
  --project /path/to/repository --source-root src/main/java \
  --classpath /path/to/dependency.jar --format json \
  --snapshot target/repository-before.json
```

Repeat `--source-root` for non-overlapping roots and `--classpath` for dependency JARs in resolution order. Source roots and mapping paths are repository-relative; CLI input/output paths and relative classpath entries are relative to the invoking directory.

The default cache is `PROJECT/.change-impact/parse-cache.json`; `--cache` overrides it. Use `--full` on workspace analysis to bypass caching. `impact --after NEW_SNAPSHOT.json` compares two saved snapshots.

`--format json` emits the versioned command report on stdout. `--output FILE` also saves the JSON report atomically, regardless of stdout format. `analyze --snapshot FILE` saves a bare snapshot. The output contract is documented in [report-schema.json](src/main/resources/report-schema.json).

### Compare committed Git revisions

Use an existing Git repository with the required history available locally and Git support for `rev-parse --end-of-options`:

```bash
java -jar target/change-impact.jar impact \
  --project /path/to/repository --from HEAD~1 --to HEAD \
  --source-root src/main/java --output target/git-impact.json

java -jar target/change-impact.jar select-tests \
  --project /path/to/repository --impact target/git-impact.json \
  --mapping /path/to/test-mapping.json
```

- Supply `--from` and `--to` together. Commit hashes, branches, tags, and commit-resolving revision expressions are accepted.
- Set `--project` to the repository root. Each configured source root must exist in at least one endpoint; an absent root at the other endpoint is treated as empty.
- Reports record the requested revision names, resolved commit IDs, `uncommittedIncluded: false`, and the resolution policy.
- The adapter reads committed tree entries and raw blobs, preserving the working tree and index. Temporary source copies are removed after analysis.
- Both endpoints use the same running JDK and explicit dependency JARs. Historical build configuration and Git content filters are outside this comparison model.
- Git comparisons use full analysis of each endpoint. `--cache` is rejected; `--full` is accepted. Snapshot options `--before`/`--after` are separate from Git revision options.
- Test selection validates source and mapped test paths against the captured new commit. The mapping JSON and dependency JARs remain explicit current inputs.

Failed Git operations report the operation name, exit code, and stderr. Symlinked sources and submodules produce incomplete-analysis diagnostics.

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

Identifiers must be unique; paths must exist within the analyzed repository or the captured new commit. Mapped types must belong to the selected inventory or retained affected identifiers from the old snapshot.

Selection checks report freshness and resolution inputs, explains the mapping behind each recommendation, and reports unmapped impact. Incomplete analysis or mappings produce an explicit full-suite recommendation. `fullSuite` is recommendation text; test execution stays in your existing build workflow.

### Exit codes

| Code | Meaning |
| --- | --- |
| 0 | Analysis completed within the supported subset, or test-selection evidence is complete. |
| 1 | Analysis, I/O, cache publication, Git operation, or incremental-equivalence verification failed. |
| 2 | Invalid arguments, revisions, snapshots, reports, mappings, source roots, or resolution inputs. |
| 3 | Incomplete analysis or uncertain test selection; inspect diagnostics and full-suite recommendations. |

## How it works

1. **Analyze sources:** [SourceAnalyzer](src/main/java/dev/changeimpact/SourceAnalyzer.java) builds an inventory of top-level types and resolves supported type/member references against source declarations, the running JDK, and configured JARs. Nested references are attributed to the enclosing top-level type.
2. **Compare changes:** content hashes and configuration fingerprints identify changed inputs. Every top-level type in a modified file is conservatively changed; renamed paths are treated as deletion plus addition.
3. **Trace impact:** [ImpactAnalysis](src/main/java/dev/changeimpact/ImpactAnalysis.java) performs deterministic multi-source BFS over reverse edges of the old/new graph union, retaining explanation paths for affected types.
4. **Reuse parsing:** [ParseCache](src/main/java/dev/changeimpact/ParseCache.java) stores checksummed JavaParser ASTs and parse diagnostics. Compatible unchanged ASTs are reused, while symbol bindings are rebuilt each run. Locking and atomic publication protect cache updates; identical cache contents are not rewritten.
5. **Recommend tests:** [TestSelector](src/main/java/dev/changeimpact/TestSelector.java) validates mappings and connects tests to affected types and their dependency paths.
6. **Read Git history:** [GitSnapshots](src/main/java/dev/changeimpact/GitSnapshots.java) resolves commit identities and feeds committed source copies into the same analyzer.

An edge `A -> B` means source type A has a supported static reference to B. Imports provide resolution context; unused imports alone do not create edges.

Configuration fingerprints include source roots, analyzer/parser compatibility, running-JDK metadata, and ordered JAR paths/content hashes. Cache documents also bind to the project path. Corrupt or incompatible caches are visibly discarded and recomputed.

The central correctness invariant is that full and incremental analysis produce identical graphs, diagnostics, impact sets, and test selections under the same supported inputs. Timing and cache statistics are excluded from semantic comparisons.

## Validation and results

The completed implementation was verified with **39 passing tests**, covering source resolution, snapshot comparison, caching, CLI behavior, controlled experiments, and Git comparisons. Two additional real-project tests are opt-in.

Coverage includes additions, deletions, renames, cycles, nested types, configuration changes, stale mappings, corrupt caches, unusual Git filenames, committed-only comparisons, and seeded edit sequences.

### Controlled regression experiments

```bash
mvn -B -ntp -Dtest=ExperimentTest test
```

The experiments use project-authored fixtures to compare recommended and full test suites across shared-utility and independent-type mutations. They report selected fractions, detected failures, runtimes, and full-suite recommendations.

Benchmark scenarios include cold analysis, warm no-change runs, small edits, highly connected types, additions, deletions, and configuration invalidation. Each scenario has five raw samples with full/incremental equivalence checked first.

Generated reports are written under ignored build output:

- [Benchmark results](target/benchmark-results.json).
- [Regression results](target/regression-results.json).

These synthetic measurements use a warmed JVM; fresh-process measurements are evaluated separately below.

### Real-project evaluation

[RealProjectTest](src/test/java/dev/changeimpact/RealProjectTest.java) validates Apache Commons CLI 1.5.0, pinned to commit `e81a871025cd2dd5bc1d3b473c3c495533e7b8f4` under the Apache-2.0 license. Evaluation operates on source copies, with the upstream license and notice retained.

```bash
git clone --depth 1 --branch commons-cli-1.5.0 \
  https://github.com/apache/commons-cli.git target/real-projects/commons-cli-1.5.0
git -C target/real-projects/commons-cli-1.5.0 rev-parse HEAD

mvn -B -ntp verify
mvn -B -ntp -DrealProject=target/real-projects/commons-cli-1.5.0 \
  -Dtest=RealProjectTest test
```

The test checks the pinned commit and license and requires the current packaged CLI. Normal builds skip these two opt-in tests.

Verified results:

- Analyzed **23 Java files, 22 top-level types, and 884 reference edges**.
- Independently checked inheritance, constructor/field, generic collection, nested-builder, and member dependencies.
- Matched full/incremental graphs, diagnostics, impact paths, and selection across content edits, API changes, unresolved and resolving additions, and deletion.
- Reused **23 cached ASTs with zero files parsed** on warm analysis; only changed files were reparsed.
- Preserved three reflection diagnostics in `TypeHandler` and recommended the full suite.
- Fixed a false diagnostic for documentation-only package-info files.

Fresh-process benchmarking used five samples per mode, a new JVM for each invocation, alternating full/cached order, and `-Xms64m -Xmx512m`. Wall time includes startup, analysis, JSON output, and exit.

Recorded median wall times on macOS/aarch64, JDK 17.0.15:

| Scenario | Full analysis | Cached analysis | Files parsed by cached mode |
| --- | ---: | ---: | ---: |
| Cold analyzer cache | 936 ms | 1026 ms | 23 |
| Warm, no source changes | 935 ms | 977 ms | 0 |
| One small source edit | 941 ms | 1074 ms | 1 |

Suppressing identical cache writes reduced the measured warm publication path from approximately **35.7 ms to 2.6 ms**. Cached parsing reduced parsing work, but total cached runtime remained higher on this small project because AST loading and repeated symbol resolution still cost time.

These are recorded evaluation samples tied to the report's JAR checksum, not guaranteed timings for every build or project. Cold analyzer cache means an empty analyzer cache; OS caches and scheduling were uncontrolled.

The opt-in evaluation generates [correctness](target/real-project-correctness.json) and [fresh-process benchmark](target/real-project-benchmarks.json) reports containing provenance, raw samples, environment details, and the packaged-JAR checksum.

## Technology stack

| Technology | Role |
| --- | --- |
| Java | CLI implementation and analyzed source language. |
| JavaParser | Parsing and supported symbol resolution. |
| Standard Java collections | Dependency graphs and traversal. |
| picocli | Command-line interface. |
| Jackson | Snapshots, reports, and cache documents. |
| JUnit 5 | Unit, integration, and controlled regression tests. |
| Maven and Checkstyle | Build, packaging, and code checks. |
| GitHub Actions | Compilation, checks, tests, and packaged-CLI smoke tests. |
| Git | Committed-revision comparison. |

Dependencies and build configuration are declared in [pom.xml](pom.xml); CI is configured in [ci.yml](.github/workflows/ci.yml).

## Supported scope

The tool analyzes classes, interfaces, and enums in explicit Java source roots, with one graph node per top-level type. Supported references include type, annotation, constructor, method, member, receiver, and inferred return/value types. Dependency inputs are explicit JARs.

Runtime dispatch, reflection resolution, framework injection, generated-source discovery, records, local type declarations, package annotations, JPMS, classpath directories, and automatic Maven/Gradle model discovery are outside the current scope. Documentation-only package-info files are supported.

Diagnostics make syntax failures, unresolved or ambiguous references, duplicate types, and observed unsupported constructs visible. Analysis covers configured source roots; changes outside those roots are outside the report.

Impact and test recommendations support review and test planning. Static reachability and complete selection evidence are not guarantees of runtime behavior or regression prevention. The current evaluation covers controlled fixtures and one small public Java project; larger-scale performance and selection quality remain to be measured.
