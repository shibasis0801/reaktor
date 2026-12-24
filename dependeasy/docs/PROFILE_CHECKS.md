# Profile and export checks

Run the inventory from the Reaktor root with a sibling or nested Dependeasy checkout.
The full profile is the default. Each command writes a separate TSV under `build/reports/modules/`.

```sh
./gradlew -Preaktor.modules=core :moduleInventory :reaktor-core:verifyStyle
./gradlew -Preaktor.modules=platform :moduleInventory
./gradlew :moduleInventory :verifyPublicModules
```

The inventory records declared project dependencies, including tests, processors and native modules.
It also checks literal `project(...).projectDir` and `project(...).layout.projectDirectory` references
for resources or test fixtures. Computed project paths require separate review.
These totals measure configuration scope. Compiling and linking targets require separate checks.

| Report | Modules | Distinct directed dependencies |
| --- | ---: | ---: |
| `core.tsv` | 36 | 98 |
| `platform.tsv` | 63 | 190 |
| `all.tsv` | 65 | 194 |

The shared rows agree across all three reports. The full graph fails the public visibility check.
Code and FFI depend directly on private Struct. Code Editor, MCP and Conductor reach it through Code.
Keep the export closed until every path has been reviewed and resolved.

| Criterion | Evidence | Failure case |
| --- | --- | --- |
| Consistent | `ModulePlacementTest` compares module handles with plane placements. The full inventory checks build scripts. | Missing, duplicate or unplaced module |
| Performant | The core inventory covers 36 of 65 projects. This measures configuration scope only. | Core budget above 36 |
| Streamlined | `ModuleProfileTest` checks that platform adds 27 modules to core and full includes both remaining modules. | Invalid profile or dependency outside the selection |
| Powerful | `StyleDebtTest` compares individual findings and tracks growth inside crowded packages. | Replaced finding, new broad suppression or extra file in a baselined package |
| Expressive | `ModuleGraph` emits sorted rows and a shortest path from each public consumer to private source. | Cyclic dependencies obscure an indirect private dependency |
| Exceptional UX | `StylePluginTest` runs the formatter twice and checks that rejected regeneration leaves the previous baseline intact. | Second pass changes the source or failed generation changes the baseline |
| Exceptional power | `ExportBoundaryTest` checks the candidate tree and historical paths, including removed binaries. | Private source, machine-local artifact or ambiguous build script |

For isolated verification, run `./gradlew test` at the root of a fresh Dependeasy checkout.
The unit tests exercise the rules. To qualify an actual export, inspect the rendered Copybara tree,
its outgoing history, secret scan and clean-build result. A source checkout contains files that the
export declaration may exclude. Keep the generated reports and any owner-specific policy outside the export.
