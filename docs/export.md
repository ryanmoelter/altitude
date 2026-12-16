# The export

`extractor export --facts <dir> --out <dir> --target <name> [--golden golden/<target>] [--split]` reads a solved facts directory and writes five files. A page that draws nodes needs only `altitude.json`, and `meta` names the others:

| `meta` field | File | Holds |
|---|---|---|
| `membersFile` | `altitude-members.json` | The [members](#members) inside each node and the edges between them. |
| `variablesFile` | `altitude-variables.json` | The [variables](#variables) inside each member and the value edges between them. |
| `branchesFile` | `altitude-branches.json` | [Branch trees](#branch-trees), without their sink terminals. |
| `branchSinksFile` | `altitude-branch-sinks.json` | The sink terminals of the same trees. A page loads it only to show sinks. |

Every number in them derives from the facts and the rule relations, never from a class or package name.

Every file carries `meta.exportId`, the first 16 hex digits of a SHA-256 over the facts files' bytes, the exporter version and the options (target, `--split`, the golden queries). A page that loads several files checks the ids agree, so it never mixes files from two runs.

The files are deterministic. Keys of maps are sorted, lists are sorted by id, and no absolute path appears. Two runs over the same commit give the same bytes, also from two checkouts at different paths. A field at its default value is left out: an empty list, `false`, `0` or `null`.

If the encoded `altitude.json` would exceed 4,000,000 characters, or with `--split`, the export splits it in two:

- `altitude.json` keeps every top-level field. Its nodes keep only the summary fields: `id`, `kind`, `name`, `container`, `feature`, `file`, `line`, `generated`, `staged`, `nonProduction`, `size`, `layer`, `layerWhy`, `layerSizes`, `layers`, `infrastructure` and `roles`. `bundles` loses `argGroups`. `meta.detailFile` names the detail file.
- `altitude-nodes.json` holds `schemaVersion`, `nodes` (a map from node id to the remaining node fields) and `argGroups`.

A page merges a node's detail into its summary by id.

The command prints the size of each file it writes.

## Identifiers

- A **node** is the outermost named class of a declaration (`class:<pkg>/<Name>`, the facts' class symbol), or `top:<path>` for the top-level declarations of one file. Anonymous objects and nested classes fold into their outermost named class.
- A **site** is `<index into files>:<line>`. `files` lists every source path, sorted.
- A **cell** is referred to by its index into `cells`, an **entry point** by its index into `entrypoints`, and an **edge** by its index into `edges`.
- A **member** is a declaration's fact id (`fun:…`, `prop:…`, `ctor:…`, `prop:…#<get>`, a local's id for a local cell), or a class id for a class's initializer. In `altitude-members.json` it is referred to by its index into `members`, and a node by its index into `nodes` of `altitude.json`.

## Top level

| Field | What it holds |
|---|---|
| `schema`, `schemaVersion` | `"altitude-export"` and `4`. Every file of the export carries the same `schemaVersion`. |
| `meta` | `target`, `gitSha`, `gitDirty`, `factsSchemaVersion`, the constants the derivations use (`params`), the layer names (`layers`), the layer hints (`layerHints`: the hints file's name and `hash`, its `rules` and its `neighbours` thresholds), row `counts` (including `members` and `memberEdges`), `detailFile` when split, and the other files' names. |
| `files` | Every source path, relative to the target root. |
| `containers` | The containment tree. |
| `features` | The horizontal slices. |
| `nodes` | Classes and files, with placement, reach, fan-in and roles. |
| `edges` | Node-to-node relations, aggregated. |
| `cells` | State cells with their writers and readers. |
| `entrypoints`, `boundaries`, `bindings`, `navigations` | The rule rows, with each row's node. |
| `bundles` | Wraps and argument groups, for drawing strands and ribbons. |
| `patterns` | A pattern vector for the target and for each feature, plus the loops. |
| `traces` | The golden traces, as hops over nodes and edges. |

## Containers

There is one containment relation. Each container has an `id`, a `kind`, a `parent`, a `name`, a `qualified` name, a `depth` and a `size` (`loc`, `decls`, `nodes`, summed over the nodes inside it).

| Kind | Id | Parent |
|---|---|---|
| `module` | `module:<gradle path>` | none |
| `sourceSet` | `sourceSet:<module>/<source set>` | its module |
| `package` | `package:<module>/<source set>/<qualified package>` | the nearest enclosing package, else the source set |
| `file` | `file:<path>` | its package |

A node's `container` is its file. A module is only one kind of container; a page can draw any level.

## Features

A feature is a horizontal slice of one module. The module's **root package** is the longest package prefix shared by its hand-written files. A feature is the root plus one more package segment, and a file directly in the root belongs to the root's own feature. The id is `feature:<module>/<package>`. A feature lists its package containers, its size and how many entry points sit in it.

## Nodes

### Placement

`placement` is the raw evidence behind the layer.

- `down`: per boundary kind, the call hops from the node to a call of that kind. The calling declaration is 1. `min` is over all the node's declarations; `median` is over its named callables that reach the boundary; `reaching` counts them.
- `up`: per entry point kind, the call hops from an entry point's callables to the node. The callable itself is 0.
- `boundaryCalls`: boundary calls the node makes, by kind.
- `entryKinds`: kinds of the entry points the node hosts.
- `cells`: cells the node owns, writes and reads.
- `ui`: composable functions, all functions, cell reads in composable code and event lambdas.
- `dataType`: the node holds data and no behavior. It is a data, enum, value, sealed or annotation class, or it declares properties and no functions. A node that owns a cell is never a data type.

Distances run over the solved call graph with two corrections:

- A `cha` call with more than `params.megamorphic` (8) candidates is left out. Such a call is generated dispatch, and it would put every candidate one hop from its caller.
- A callback lambda is entered only after its gate. The gate is the lambda's nearest enclosing callable, or its class and constructors. Another entry point's callable is entered only by a static call. Without these, a shared component's caller reaches every lambda anyone passed to it, and framework dispatch reaches every screen.

### Layer

`layer` is an index into `meta.layers`: 0 `external`, 1 `data`, 2 `presentation`, 3 `ui`. Three steps set it:

1. The **flow vote**: the first rule of the table below that matches. `layerFlowVote` holds its layer.
2. The **hints**: rules from a data file, each adding its weight to one layer. The flow vote adds 1. The highest score wins. A tie, or no vote at all, leaves the node unplaced.
3. The **neighbours**: for a node still unplaced, the layer of the placed nodes around it.

`layerWhy` names what decided:

- a rule of the table, when no hint matches or the matching hints all agree with it,
- `hints:<ids>` (the winning layer's hints, `+<rule>` when the flow vote agrees), `pin:<id>`, `tie` or `pinTie`,
- `neighbours`.

| `layerWhy` | Rule | Layer |
|---|---|---|
| `boundaryTarget` | The node holds the library end of a boundary: a boundary target in the sources, or an operation class. | 0 |
| `composable` | It hosts no entry point, and at least half its functions are composable. | 3 |
| `entryHost` | It hosts an entry point. | 2 |
| `boundaryCaller` | It makes a boundary call that is not telemetry (`posthog`, `sentry`). | 1 |
| `closerToBoundary:d<=u` | It reaches a data boundary in `d` hops and is reached from an entry point in `u`, and `d <= u`. | 1 |
| `closerToEntry:d>u` | The same, with `d > u`. | 2 |
| `reachesBoundary` | It reaches a data boundary and no entry point reaches it. | 1 |
| `inheritsFromCallers` | A data type, or a node no rule above placed. It takes the lowest layer among its direct callers, repeated until nothing changes. A caller in layer 0 counts only when no other caller is placed, because an external adapter builds the models it returns. | caller's |
| `unusedDataType`, `unplaced` | Nothing places it. `layer` is absent. | none |

Direct callers are joined by `static`, `cha`, `actual`, `init` or `delegateAccessor` call edges, not by callbacks.

Roles read the flow vote, never the hints, so a hint that matches a role never depends on another hint. The inheritance rule reads the flow votes of the callers too.

### Layer hints

The hints live in `models/layer-hints.yaml`, which ships inside the solver with the library models. Each hint has an `id`, a `match`, a `layer`, a `weight` (default 1), and optionally `pin: true` and `on`.

- `match` takes `annotation` (a dotted class), `name` and `package` (globs with `*` and `?`), `supertype` (a dotted glob over every supertype the sources declare, transitively) and `role` (a role name, or `role:kind` for a role whose `kinds` evidence lists that kind). Every field given must match.
- `on` is `class`, `member` or both. A hint that names only an annotation votes for both by default; every other hint votes for classes. A member's subject has its name, its node's package and its own annotations (a property's getter included), and no supertypes or roles.
- A matching pin wins outright. When pins of the same top weight name different layers, the node is unplaced (`pinTie`).

A member takes its node's layer, with `lyWhy` `class`, unless the hints that match the member itself outvote it. The node's layer counts 1 there. A composable member (weight 3) therefore draws as `ui` inside any class.

Each node carries the votes in its detail fields:

| Field | What it holds |
|---|---|
| `layerScores` | Votes per layer index. |
| `layerHints` | The ids of every matching hint, in file order. |
| `layerFlowVote` | The flow vote's layer, absent when it placed nothing. |
| `layerConflict` | A hint disagrees with the flow vote, the winner leads by 1 or less, or, for a node the neighbours placed, the placed nodes one level further out favour another layer. A level that holds the whole module and source set never counts as disagreeing. |
| `layerInferred`, `layerNeighbours` | `neighbours`, with the `level` (`file`, `package`, `parent`), `container`, line-weighted `share` and `count` of placed nodes it used. |

The neighbours vote looks at the node's file, then its package, then its parent package and everything under it, always within its module and source set. A level counts when it holds at least `minSiblings` (3) placed nodes, or in the file the one other node, and one layer holds at least `minShare` (2/3) of their lines. A level that holds the whole module and source set needs `moduleShare` (0.9). Only nodes the flow vote and the hints placed count, so nothing the neighbours place moves another node. `maxLevel` (3) stops the walk.

### Reach, fan-in and infrastructure

- `reach.entries`: the entry points whose gated reach includes one of the node's declarations. `reach.byContainer` lists their distinct `feature` and `module`.
- `fanIn`: the nodes that depend on this one, as `nodes` (a count), `features` (other than its own) and `layers`. A node depends on another when it calls it directly, reads one of its cells or is injected with it. Value edges stay out, because an argument flows against the dependency.
- `infrastructure.score`: the share of all features that use the node or reach it from their entry points. `flag` is true when the node is used by at least `params.infraFeatures` (3) other features, reached from 3 features, or used from 3 layers. `why` lists the conditions that held.
- `misplaced`: the node's feature has entry points of its own, but every entry point that reaches the node sits in one other feature. `container` is the node's feature and `reachedOnlyFrom` the other one.

### Roles

Each role carries an `evidence` object. A node may have several roles. No role reads a class or package name.

| Role | Holds when | Evidence |
|---|---|---|
| `entryPoint` | It hosts an entry point. | `kinds` |
| `screenHost` | An entry host with composable functions. | `composableFuns`, `propertyCells` |
| `stateHolder` | It owns a cell held in a property. | `propertyCells`, `mechanisms`, `readByNodes` |
| `uiState` | It owns local cells and has composable functions. | `localCells` |
| `stateWriter` | It writes cells another node owns. Writes into a cell of a staged node (a test, preview or fake class) do not count. | `cellsOfOtherNodes`, `owners` |
| `uiReader` | Its composable code reads cells. | `uiReads` |
| `uiComponent` | The `composable` layer rule holds. | `composableFuns`, `funs` |
| `boundaryAdapter` | It makes a boundary call. | `calls` |
| `externalAdapter` | The `boundaryTarget` rule holds. | `generated` |
| `mediator` | Not an entry host, no composables, not data. It reaches a data boundary and has presentation-layer direct callers. | `presentationCallers`, `propertyCells`, `boundaryHops`, `callsBoundaryDirectly` |
| `diGraph` | It is the graph or the provider of DI bindings. | `graphBindings`, `providedBindings` |
| `navigator` | It makes navigation calls. | `navigations` |
| `pureData` | `placement.dataType` holds. | `modifiers` |

A node is `staged` when only tests, previews or fakes run it: it sits in a test source set, under a preview annotation, or is a fake. `nonProduction` names which: `test`, `preview` or `fake`. Whether a declaration is staged is the tracer's production check (`Program.isStaged`), the same one that ranks trace paths: a declaration or anything around it is in a test source set, carries an annotation whose simple name contains `Preview`, or is a class whose name contains `Fake` not followed by a lowercase letter. A top-level file node is staged only in a test source set.

## Edges

An edge aggregates every fact of one `kind` from one node to another. Self edges are dropped; the member edges keep what happens inside a node. `count` is the number of distinct facts, `sites` lists up to `params.evidenceSites` (3) of their positions in source order, and `detail` counts the facts by subkind.

| Kind | From → to | `detail` keys |
|---|---|---|
| `call` | caller → callee, over every solved call edge except `di` and `cell` | the call edge's `via` |
| `di` | injection site → provider | `accessor` (a graph accessor call) or `injection` (an injected value) |
| `value` | where a value flows from → where it flows to, over value flows other than `memberOf`, `partOf`, `contentOf` and `di` | the flow's `kind` |
| `cellWrite` | writing node → cell owner | the write op |
| `cellRead` | cell owner → reading node | the read op |
| `navigation` | navigating node → destination | the navigator op |

`crossesLayer` and `crossesFeature` compare the two ends.

## Cells

A cell is a state container the solver found. `holder` is the declaration that holds it, `owner` its node and `scope` is `property` or `local`. `mechanism` names the library type. `elementType` is the node of the cell's first type argument, when that type is in the sources. `writers` and `readers` group accesses by node, op and `context`: `ui` in composable code or a content lambda, `uiEvent` in an event lambda a composable passes, else `code`. The initial value is not a write.

## Bundles

- `wraps`: from each `partOf` flow, the node of the inner value's type and the node of the outer object's type. A chain of wraps forms a strand.
- `argGroups`: a call between two nodes with at least two non-receiver arguments. `params` names the parameters in order, and `types` gives each argument's type node. Arguments of one call form a ribbon.

## Patterns

`patterns.target` and each entry in `patterns.features` hold `counts`, a `label` and `because`, the counts the label rests on.

| Count | Meaning |
|---|---|
| `nodes`, `entryHosts`, `hostsWithUi`, `hostsOwningState` | Nodes, entry hosts, entry hosts with composables, entry hosts that own a property cell. |
| `holders.perScreen`, `holders.shared`, `holders.unreached` | State holders that are not entry hosts, by how many screen hosts reach them: one, several, none. |
| `mediators` | Nodes with the `mediator` role. |
| `cells.<scope>`, `cells.property.<owner role>` | Cells, by scope and by their owner's role. |
| `writes.<context>`, `writes.<context>.to.<owner role>`, `writes.crossNode` | Cell writes, by context and owner; writes into another node's cell. |
| `reads.ui.of.<owner role>` | Cell reads in composable code, by owner. |
| `eventCalls.sameNode`, `eventCalls.otherNode` | Calls from event lambdas, inside or outside the lambda's node. |
| `singleStateHosts` | Entry hosts whose only non-Compose property cell has an element type in the sources. |
| `reducers` | Functions shaped `(S, E) -> S`, where E is a sealed type in the sources. |
| `loops`, `loops.<owner role>` | Loops, by the role of the written cell's owner. |
| `loopReaders.deepest.<owner role>` | Nodes with a loop, by the deepest owner role among their loops. |

The owner roles, deepest first, are `repository` (a mediator that makes a non-telemetry boundary call), `mediator`, `host` (an entry point), `ui` and `other`.

A **loop** is a unidirectional data loop. Composable code in the reader node reads a cell. One of the reader's event lambdas reaches, within `params.loopHops` (40) call hops, a write to that cell, or to a cell whose element flows into it. Staged writers and staged owners do not count. `patterns.loops` lists each one: the cell read, the cell written, its owner and owner role, the reader, the writer and the hops.

The label joins these parts with "with a":

- **screen-hosted MVP**: some entry hosts own state and have composables, event lambdas call into their own node, and fewer state holders serve one screen each than hosts own state.
- **MVVM**: otherwise, if per-screen holders are at least as many as hosts owning state.
- **MVI**: there are reducers, and at least half the hosts owning state have a single typed state.
- **`<role>-level unidirectional loop`**: the owner role that is deepest for the most loop readers. A tie goes to the deeper role.
- **stateless request handling**: none of the above, no property cells and some entry hosts.

## Members

`altitude-members.json` holds `schema` (`"altitude-members"`), `schemaVersion`, `target`, `classes`, `members`, `edges` and `counts`. Its rows use short keys, because it has one row per member and per member edge. Members are sorted by node, then by position.

### What a member is

A member is a declaration directly inside a node's class, one of its nested classes, or a file's top level:

| `k` | Declaration |
|---|---|
| `function` | A function, or a property accessor the source writes (flag `get` or `set`). A delegated accessor has no body and belongs to its property. |
| `constructor` | A constructor the source writes. |
| `initializer` | A class's implicit constructor, or, for a class with none, the class itself (its id is the class id). It stands for initializer code the facts attribute to the class rather than to a constructor or property, such as an object's `init` block. |
| `property` | A property or an enum entry (flag `enumEntry`). |
| `cell` | A property that holds a cell, a local that holds one, or a cell with no holder (its id is the creating call's id). A local cell's `p` is the member it lives in. |

Everything else belongs to the member around it: lambdas, parameters, locals, local functions, local classes and anonymous objects. A property's initializer and delegate belong to the property. `lam` counts a member's lambdas. Nested classes are not nodes; they are listed in `classes`, and a member declared in one points to it with `c`. Every declaration of a node is the node's class, a nested class, a member, or belongs to exactly one member.

| Key | Holds |
|---|---|
| `id` | The member's id. |
| `n` | Index into `nodes` of `altitude.json`. |
| `k` | The kind above. |
| `name` | The short name. A constructor or initializer takes its class's name, an accessor its property's. |
| `sig` | A label of at most 40 characters: `name(ParamTypes): Return`, `name: Type`, `get name`, with package prefixes dropped. |
| `f`, `l` | Index into `files`, and the first and last line. |
| `s` | The lines the member owns. Each line of a node goes to the smallest member span that holds it, so a node's member sizes never overlap and sum to at most its `size.loc`. A member that shares all its lines with a smaller one has size 0: a property written on one line with its getter, or a constructor whose parameters are properties on its own line. Lines no member holds, such as an `init` block after an explicit constructor, count for the node only. |
| `v` | `private`, `protected` or `internal`; absent for public. |
| `fl` | Flags: `composable`, `suspend`, `override`, `generated` (in a generated file), `inline`, `operator`, `abstract`, `open`, `expect`, `actual`, `noBody`, `var`, `lateinit`, `const`, `delegated`, `ctorParam`, `implicit`, `get`, `set`, `enumEntry`. |
| `cell` | Indices into `cells` of `altitude.json` that the member holds. A wrapper's local copied per call site holds several. |
| `p`, `c` | The member a local cell lives in, and the nested class the member is declared in. |
| `lam` | Lambdas inside the member. |
| `np` | `test`, `preview` or `fake` when the member is staged, by the same check as a node's `nonProduction`. |
| `ly`, `lyWhy` | The member's layer, as an index into `meta.layers`, and why: `class` when it takes its node's layer, `hints:<ids>` when its own hints outvote that (see Layer hints). |
| `layerScores`, `layerHints` | Only when `lyWhy` is not `class`: the member's votes, its node's layer counting 1, and its matching hints. |

A node carries `layerSizes`, the lines of its members per `ly`, and `layers`, the layers its members span, sorted. Its own `layer` is unaffected.

A nested class row has `id`, `n`, `name`, `f`, `l` and `c`, the nested class around it.

### Member edges

A member edge aggregates every fact of one kind from one member to another, over the same facts as the node edges and with the same direction. A value flow counts between the members around its two locations. A cell write runs from the writing member to the cell's member, and a cell read from the cell's member to the reading member. Unlike node edges, member edges inside one node are kept; only an edge from a member to itself is dropped.

| Key | Holds |
|---|---|
| `a`, `b` | Indices into `members` of the two ends. |
| `k` | `call`, `di`, `value`, `cellWrite`, `cellRead` or `navigation`. |
| `c` | Distinct facts. |
| `s` | Up to 2 sites, in source order. |
| `d` | The facts by subkind, as a node edge's `detail`. |
| `e` | Index into `edges` of `altitude.json` of the node edge this one is evidence for. Absent when both members are in one node. |

Every node edge has at least one member edge with its index in `e`, and grouping member edges by `e` gives the node edges back. A node edge's `count` can be less than the sum of its member edges' counts, because one `cha` call reaches several members.

`counts` has `members`, `classes`, `edges`, `members.<kind>`, `edges.<kind>` and `edges.<kind>.inNode`.

## Variables

`altitude-variables.json` holds `schema` (`"altitude-variables"`), `schemaVersion`, `target`, `lambdas`, `vars`, `edges` and `counts`. A variable is a value holder inside a member, so a page can select one value of a composable rather than the whole member. Variables are sorted by member, then by line and column, with temporaries last.

| `k` | Variable |
|---|---|
| `param` | A parameter of a function or constructor. |
| `receiver` | A function's `this`, or a lambda's receiver. Its `n` is `this` or `receiver`. |
| `local` | A local, a destructured component or a delegated local (`val x by flow.collectAsState()`). |
| `lambdaParam` | A lambda's parameter, `it` included. |
| `temp` | An expression a trace or tree hop lands on that is no declaration. Only such temporaries are listed. |

A local captured by a lambda stays one variable; its `cap` lists the lambdas. A reference to a variable resolves to it, and so do a delegated local's accessors and delegate. The facts give a reassigned `var` one declaration, so it is one variable.

| Key | Holds |
|---|---|
| `id` | The declaration's fact id, or for a temporary, its location id. |
| `m` | Index into the members file's `members`. A local that holds a cell belongs to the cell's member, whose `p` is the member around it. |
| `k`, `n`, `l` | The kind above, the name and the declaration line. |
| `lam` | Index into `lambdas` of the innermost lambda the variable is declared in. |
| `t` | The declared type, when the facts have one. |
| `lbl` | A label with context. A lambda's `it` reads `map → it`, after the call the lambda is passed to. A temporary reads `fetch()`, `name`, `Type()`, its literal, `lambda`, `::ref` or `return`. |
| `dl` | The local is declared with `by`. |
| `ds` | The `componentN` a destructured local takes. |
| `rem` | The local is initialised from `remember { }`. This is not a cell. |
| `cap` | Lambdas that capture the variable. |
| `rank` | `stateRead` (it reads a cell, holds one, or is declared with `by`), `eventCapture` (an event lambda captures it), `output` (it is passed on as an argument or receiver) or `other`, so a page can list the important ones first. |

A lambda row has `id`, `m`, `o` (its position among the member's lambdas), `l` (first and last line), `p` (the lambda it is nested in) and `cmp` (it runs as composable content, or is passed to a composable function-typed parameter).

A variable edge has the member edge's keys, with `a` and `b` indexing `vars`. It aggregates the value flows from one variable to the next variable downstream, walking through temporaries and other locations that are no variable, and `d` counts the flow kind that enters `b`. `e` is the member edge it refines, absent inside one member. Every trace hop and tree hop names the variable of each end, so its `fromVar` belongs to its `fromMember`, or to a local cell whose `p` is that member.

`counts` has `vars`, `vars.<kind>`, `rank.<rank>`, `vars.delegated`, `vars.remembered`, `lambdas`, `lambdas.composable`, `edges` and `edges.inMember`.

## Traces

Each golden query under `--golden` runs again over the facts, through the same search `extractor trace` uses. A trace has `name`, `query`, `comment`, `kind` (`call` or `value`) and `legs`. A leg has its endpoints, its `hops` and `nodePath`, the nodes it passes through with consecutive repeats collapsed.

A hop has `from`, `to`, `kind` (the call edge's `via` or the flow's kind), `site` (`path:line`, as the trace text prints it), the model `rule`, `fromNode`, `toNode` and `edge`, the index of the aggregated edge it belongs to. `wrapDepth` is how many objects deep the traced value is after the hop: `partOf` and `heldBy` add one, and `memberOf` or `contentOf` into an element take one away.

Every hop also names the members it runs between, and carries the notes the trace text prints as fields:

| Field | Hops | What it holds |
|---|---|---|
| `fromMember`, `toMember` | all | The member of each end. A library hop has no `toMember`. |
| `fromVar`, `toVar` | all | Index into the variables file's `vars` of each end's variable. |
| `memberEdge` | all | Index into the members file's `edges` of the member edge the hop belongs to; absent inside one member. |
| `candidates` | `cha` | The call's dispatch candidates. |
| `fanOut`, `witness` | `fnValue` | The function values that reach the invoke, and the flow edges that carry this one there. |
| `otherSites` | call | Further call sites between the same caller and callee (`+N more call sites`). |
| `role`, `invoker` | `invoke` | The model's role for the lambda and the library callable that runs it. |
| `async` | call | The callee runs after the call returns: a `cell` hop, or an `invoke` whose model role says it runs asynchronously or in a coroutine. The models have no structured marker; this reads the role text. |
| `cell`, `cellOp`, `through` | `cell` | The cell the hop joins, its write and read operations, and the derived streams between them. |
| `cell`, `fromCell` | value | The cell whose contents the hop writes, and the one whose contents it reads. |
| `construction`, `projection`, `container`, `heldBy` | value | The hop is a `partOf`, `memberOf`, `contentOf` or `heldBy` edge: it derives a value instead of moving it. |
| `containerChoices` | `contentOf` | The containers the hop may step out of, when more than one (`container, 1 of N`). |
| `fanIn` | value | The values that meet at the target, when more than one. |
| `anyContainer` | value | The hop reads a container's contents with nothing on the path to say which container, or steps into another container's contents than the one the path holds (`docs/models.md`). |
| `unmatchedReturn` | `return` | The hop may return to a call the path never entered, because a slot read inside one run forgot the calls. |
| `anyInstanceOf` | value | The class property the hop leaves, which stands for that property of every instance. |
| `property` | `memberOf` | The property read. |
| `field` | `partOf` | The constructor or `copy` parameter the value is passed as. |
| `fieldMismatch` | `memberOf` | The read takes another property than the one the path built the object with: the innermost `partOf` the path is still inside names the field, and a container entered since hides it. The trace text marks the hop `[field mismatch: built in as <field>]`. The search ignores it; the path is the same either way. |
| `nonProduction` | all | The hop lands in staged code. |
| `landmark` | value | What the hop adds to the skeleton: a cell it enters or an object it builds. |

A leg carries the search's summary:

- `cost`: for a value leg, the path cost the search ranks by: `anyInstanceReads`, `stagedHops`, `conflation`, `derivedHops`, `length`. For a call leg, only `length`. `costText` is the cost as the trace text prints it.
- `paths`: for a call leg, the simple paths within the depth limit. A value search counts no total.
- `equalCostPaths`: paths of the shown path's cost, its length for a call leg.
- `countsIncomplete`: a count stopped at the tracer's limits (1000 call paths, 2,000,000 search steps, 1,000,000 equal-cost value paths), so it is a lower bound.
- `skeleton`: for a value leg, its start, the cells it enters and the objects it builds, and its goal.

`matchesGolden` is true when every hop renders the same as the hop line of the golden trace text.

## Branch trees

`altitude-branches.json` holds `schema` (`"altitude-branches"`), `schemaVersion`, `target`, `locs`, `strs`, `hops`, `trees`, `links` and `counts`. A branch tree is every path `trace --value` would print between one root and each terminal it reaches, merged where the paths share a prefix. `extractor branches` prints one tree for any value `trace` can name, as text or with `--json` in this file's shape.

`locs` lists location ids, and every `loc` field is an index into it. `strs` lists the strings hop records name. `hops` lists hop records, each once, and segments index into it. Every tree of the file shares the three tables. A hop record carries a trace hop's fields under short keys:

| Key | Trace hop field |
|---|---|
| `f`, `t` | `from`, `to`, as indices into `locs`. |
| `k`, `r` | `kind`, `rule`, as indices into `strs`. |
| `s` | The site, as `<index into files>:<line>`. |
| `fm`, `tm`, `fv`, `tv` | `fromMember`, `toMember`, `fromVar`, `toVar`. |
| `e`, `me` | `edge`, `memberEdge`. |
| `w` | `wrapDepth`. |
| `c`, `fc` | `cell`, `fromCell`. |
| `cc`, `fi` | How many `containerChoices` and `fanIn` values there are. |
| `ai`, `p`, `fd`, `lm` | `anyInstanceOf`, `property`, `field`, `landmark`, as indices into `strs`. |
| `x` | Bits: 1 `anyContainer`, 2 `fieldMismatch`, 4 `nonProduction`, 8 `unmatchedReturn`. |

### Sinks

The sinks file, `altitude-branch-sinks.json`, holds the `sink` terminals and every point and segment only their paths use. Each of its `trees` names its tree in the branches file by `tree`, and its `points`, `segments` and `terminals` continue that tree's numbering, so appending them gives the whole tree. It has its own `locs`, `strs` and `hops`. In the branches file a point's `sk` counts the sink terminals whose path passes it.

### Links

`links` serves a page that stitches trees at cells: a value read from a cell comes from whatever wrote it. Each row has `cell` (an index into `cells`), `w` (the `[tree, terminal]` pairs whose `cellWrite` terminal writes it), `rd` (the pairs whose `cellRead` terminal reads it) and `r` (the trees rooted at it).

A row also says whether a write and a read take the same part of the cell's contents. An access path lists fields, outermost first and at most 3 deep. `[]` is a container, `*` a field the facts cannot name, and `…` ends a deeper path. An empty path is the whole contents.

| Key | Holds |
|---|---|
| `wa` | For each of `w`, where the writer's value sits in the contents: the constructor fields its path built it into and still holds it inside. |
| `rc` | The `[tree, terminal]` pairs of the trees in `r`, except sinks: each chain the contents take. |
| `ra` | For each of `rc`, the properties the chain reads from the contents before it builds anything. |
| `compat` | For each of `w`, one character per `rc`: `m` when one access path is a prefix of the other, `x` when they name different fields, `u` when a container, an unnamed field or the depth limit decides it. |
| `instance` | `any` when the cell is a class property, so the facts cannot tell whether the write and the read are on one instance; absent for `same`. |

`counts` has `links.compat.<match|mismatch|unknown>` over every pair.

The export precomputes these roots:

| `root.kind` | `root.dir` | Root |
|---|---|---|
| `cell` | `forward` | Every cell's contents. `ref` indexes `cells`. |
| `boundary` | `forward` | Every boundary call's result. `ref` indexes `boundaries`. When a library call the models do not describe consumes the result, such as SQLDelight's `executeAsList()`, the root also takes that call's result, up to 50 calls deep. |
| `boundary` | `backward` | Every boundary call's arguments and receivers. |
| `traceEnd` | `forward`, `backward` | Each golden value trace: forward from its start, backward into its end. `label` names the trace. |

The `branches` command's root has kind `value`.

### Terminals

A forward tree ends at a `boundary` (an argument or receiver of a boundary call; `ref` indexes `boundaries`), a `cellWrite` (a cell's contents; `ref` indexes `cells`), `ui` (a value a composable member other than the root's reads; `ref` indexes the members file's `members`, and `at` indexes `locs` with the variable or property read; a temporary the member hands to a library call, such as `Text`, shares one terminal with no `at`; a container slot or a call result is never a `ui` terminal, and the path carries on to the read) or a `sink` (a location with no outgoing edge that is an argument or receiver of a library call; `ref` is its member). A backward tree ends at a `boundary` (a boundary call's result), a `cellRead` (a cell's contents) or an `entry` (a parameter of an entry point; `ref` indexes `entrypoints`). One terminal stands for every location with the same kind, `ref` and `at`, and the tree keeps the path to the first of them the search settles, when that path passes no stop.

`options.stops` lists the terminal kinds a path may not pass through: `boundary`, `cellWrite` and `ui` forward, and `boundary`, `cellRead` and `entry` backward. `--through-cells` drops the cell kinds. The search does not stop there, because stopping would change which of two equal-cost paths it reaches first, and the tree's path to a terminal would no longer be the one `trace` prints. A terminal whose best path passes a stop gets a second search that does not continue past a stop, and takes that search's best path, marked `detour`, when it is clean. Nearly every detour crosses an any-instance read, which is a guess rather than a route, so the tree leaves those out, and the second search does not continue past an any-instance read or a hop outside production code either. `trace` prints another path to a detour terminal. A `ui` terminal whose path passes another `ui` terminal of the same member is left out: the value entered the composable there. `options.matched` is always true: a path leaves a function through the call it entered by.

A terminal has its `point`, `kind`, `ref`, the path `cost`, `equalCostPaths` (capped at 1,000,000), `clean` and `segments`: the segments from the root's end to the terminal's, in data-flow order. Concatenating their `hops` gives the trace path. A terminal is `clean` when its path has no any-instance or any-container read, no field mismatch, no unmatched return and no hop outside production code. The path cost does not count field mismatches, so a mismatched path can still be the best one. `mismatch` lists the segments where the terminal's own path mismatches. The tree keeps approximate terminals and marks them.

### Points and segments

A point is a place the tree's shape changes. Its `kind` is the first that applies of: the `root`, a `terminal`, a `branch` (paths part), a `merge` (a location the tree reaches under two contexts; the first such node on a path is the merge), a `join` (the object a `partOf` builds) and a `split` (the object a `memberOf` reads from). Each has `loc`, `member` and `node`.

A segment runs between two points, `a` upstream and `b` downstream, whatever the tree's direction. It has `hops`, `hopCount`, the `members` it passes in order, its `cost`, and `approx`: `anyInstance`, `anyContainer`, `fieldMismatch`, `unmatchedReturn` and `staged` when one of its hops is one. In a backward tree, a hop that two paths share has `fieldMismatch` when either path mismatches there, because whether a read mismatches depends on what the path built before it. A terminal's `mismatch` says which paths do. The hop's `wrapDepth` counts from the start of the first terminal path through it.

`siblings` names, at a join, the other values built into the object (`name` is the parameter), and at a split, the other properties read from it (`name` is the property). A sibling has no `terminalCount`: that would take a tree per sibling.

### Limits

If the branches file would exceed 8,000,000 characters, it keeps hop records only for segments with no any-instance read and no staged hop. The others keep `hopCount` and no `hops`, and `counts.hopDetailDropped` is 1. A forward search takes at most 50,000,000 steps. A first search that passes no stop lists the terminals the tree can keep or detour to, and the forward search ends once each of them has its first state settled. That first search takes at most 1,000,000 steps; past that, the forward search runs to the end. A backward tree first searches back from the root over reversed edges, once with every path and once with only clean paths that pass no stop, each capped at 3,000,000 states. Its states know the innermost call a path may be inside of, so it rules out most terminals that only reach the root through a call they never entered, and gives a lower bound on what the rest of a path costs from any state. Each terminal then gets a forward search that steers by that bound, capped like `trace --value` at 2,000,000 steps. It finds a path of the cost `trace` finds. Among paths of equal cost it may take another than `trace` prints and count them differently. At a location that sees more than four held lists, a search strips the list of each later state (`docs/models.md`), so which states it strips depends on the order it reaches them. There a path's cost and hops can differ from those of a search that tells every container apart, in a forward tree as in a backward one, and a backward tree's can also differ from what `trace` finds. A tree that hit a cap has `truncated`.

`counts` has `trees`, `trees.<dir>.<kind>`, `truncated.<dir>.<kind>` and `terminals.<kind>`.
