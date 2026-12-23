# SpecConvert — Conversion Logic Notes

CNCF Serverless Workflow **0.8 → 1.0** | `src/main/java/org/openworkflow/migrationtool/SpecConvert.java`

---

## Processing Pipeline

```
1. Read  →  2. Convert  →  3. Serialise  →  4. Validate  →  5. Write report
```

The input file is parsed into a 0.8 SDK object (`io.serverlessworkflow.api.Workflow`). The `convert()` method builds a **new** 1.0 SDK object tree — nothing from the source is mutated. The output is serialised to the format implied by `-f` (default `yaml`). After the file is written, `OutputValidator` reads it back as a `JsonNode` and validates the structural correctness of every translated element. Findings are forwarded to the `ReportCollector` and included in the migration report.

---

## CLI Usage

```
ows-migrate <input-file> [options]

  -o, --output           Output file path (default: <input-stem>-migrated.yaml)
  -f, --format           Output format: yaml or json (default: yaml)
  -n, --namespace        Namespace in the 1.0 document header (default: default)
  -r, --report           Report file path (default: <input-stem>-report.json|md)
      --report-format    Report format: json or markdown (default: json)
      --strict           Treat warnings as failures; exit 1 if any warnings occur (default: false)
```

### Argument validation

- `-o` and `-f` should agree on extension. Passing `-o out.json -f yaml` (or vice-versa) will default to the file extension passed in the `-o` argument.
- `--report` and `--report-format` are subject to the same check (`.json` ↔ `json`, `.md`/`.markdown` ↔ `markdown`).

---

## Top-level Structure

The 0.8 document is a flat object. The 1.0 document wraps everything inside two top-level keys: `document` and `do`.

**0.8 input**
```json
{
  "id": "helloworld",
  "version": "1.0",
  "specVersion": "0.8",
  "namespace": "default",
  "states": [ ... ]
}
```

**1.0 output**
```json
{
  "document": {
    "dsl": "1.0.0",
    "namespace": "default",
    "name": "helloworld",
    "version": "1.0"
  },
  "do": [ ... ]
}
```

---

## `document` Block — Field Mappings

| 0.8 field      | 1.0 field            | Notes                                     |
|----------------|----------------------|-------------------------------------------|
| `specVersion`  | `document.dsl`       | Hard-coded to `"1.0.0"`                   |
| `id`           | `document.name`      | Direct copy; defaults to `"unnamed"`      |
| `namespace`    | `document.namespace` | Set from `-n` flag; defaults to `"default"` |
| `version`      | `document.version`   | Copied if already semver; `1`/`1.0` padded to `1.0.0` (INFO issue); anything else becomes `"0.0.1"` (WARNING); defaults to `"0.0.1"` |
| `name`         | `document.title`     | Copied if present; omitted if absent      |
| `description`  | `document.summary`   | Copied if present; omitted if absent      |

---

## `do` Block — State Conversion

The 0.8 `states` array becomes a 1.0 `do` array. Each state becomes a single-key object keyed by the state's `name`.

| 0.8 state type | 1.0 task type                      | Transformer class            |
|----------------|------------------------------------|------------------------------|
| `inject`       | `set`                              | `Inject`                     |
| `sleep`        | `wait`                             | `Sleep`                      |
| `switch`       | `switch` (data) / `do [ listen + switch ]` (event) | `Switch`      |
| `parallel`     | `fork`                             | `Parallel`                   |
| `operation`    | `do` (sequential) / `fork` (parallel) | `Operation`               |
| `event`        | `listen`                           | `Event`                      |
| `forEach`      | `for`                              | `ForEach`                    |
| `callback`     | `do [ call + listen + switch ]`    | `Callback`                   |

Any state type not listed above is skipped with an `[ERROR]` report entry and a manual task.

---

## State Conversion Details

### `inject` → `set`

The state's `data` object is copied directly into a `set` wrapper.

```yaml
# 0.8
name: Hello State
type: inject
data:
  result: Hello World!

# 1.0
Hello State:
  set:
    result: Hello World!
```

---

### `sleep` → `wait`

The `duration` ISO 8601 string is parsed into discrete `DurationInline` components. Years and months have no `DurationInline` fields and are folded into `days` (years × 365, months × 30). Zero-valued components are suppressed from the output.

```yaml
# 0.8
name: SleepFiveSeconds
type: sleep
duration: PT5S

# 1.0
SleepFiveSeconds:
  wait:
    seconds: 5
```

| Input      | Output `wait`                          |
|------------|----------------------------------------|
| `PT5S`     | `seconds: 5`                           |
| `PT1H30M`  | `hours: 1, minutes: 30`               |
| `P2DT3H4M` | `days: 2, hours: 3, minutes: 4`       |
| `P1Y`      | `days: 365` (approximate)              |

---

### `switch` → `switch` / `do [ listen + switch ]`

The translation depends on which condition type the state uses.

#### Data conditions (`dataConditions`) → plain `switch`

Each `dataConditions` entry becomes a named switch case with a `when` predicate on the current workflow data. The `defaultCondition` becomes the `"default"` case.

```yaml
# 0.8
name: CheckApplicant
type: switch
dataConditions:
  - name: Applicant is adult
    condition: "${ .age >= 18 }"
    transition: ApproveApplication
defaultCondition:
  transition: RejectApplication

# 1.0
CheckApplicant:
  switch:
    - applicantIsAdult:
        when: .age >= 18
        then: ApproveApplication
    - default:
        then: RejectApplication
```

Condition names are **camelCased** for use as YAML keys (e.g. `"Applicant is adult"` → `applicantIsAdult`).

##### EL expression handling

0.8 conditions written as `${ ... }` are passed through to the 1.0 `when` value unchanged. The 1.0 spec supports (and encourages) the `${ }` wrapper around jq expressions, so no stripping or transformation is performed.

---

#### Event conditions (`eventConditions`) → `do [ listen + switch ]`

An event-based switch waits for one of N events and routes based on which arrived. The correct 1.0 idiom is a two-step composite:

1. **`listen`** with `any: [...]` — one filter per `eventRef`, resolved to a CloudEvent `type`. Blocks until one of the listed events arrives and makes the received event available as task output.
2. **`switch`** — one trivial `when: .type == "<cloudEventType>"` case per `eventCondition`, routing to the transition target. The `defaultCondition` becomes the `"default"` case.

The `eventRef` name is resolved against the workflow's top-level `events` definitions to obtain the CloudEvent `type`; if no definition is found the `eventRef` name is used as-is. The `eventRef` name is lowercased to form the switch case key.

```yaml
# 0.8
name: CheckVisaStatus
type: switch
eventConditions:
  - eventRef: visaApprovedEvent
    transition: HandleApprovedVisa
  - eventRef: visaRejectedEvent
    transition: HandleRejectedVisa
defaultCondition:
  transition: HandleNoVisaDecision

# 1.0
CheckVisaStatus:
  do:
    - CheckVisaStatusListen:
        listen:
          to:
            any:
              - with:
                  type: visaApprovedEvent
              - with:
                  type: visaRejectedEvent
    - CheckVisaStatusRoute:
        switch:
          - visaapprovedevent:
              when: .type == "visaApprovedEvent"
              then: HandleApprovedVisa
          - visarejectedevent:
              when: .type == "visaRejectedEvent"
              then: HandleRejectedVisa
          - default:
              then: HandleNoVisaDecision
```

Each `EventCondition` may have a `transition` **or** an `end` marker. If `end` is present, the case `then` is set to `"end"`. If neither is present a `"TODO"` placeholder is emitted with a `WARNING / state_transformation` report entry.

---

### `parallel` → `fork`

Each named branch becomes a `do` task inside `fork.branches`. The `completionType` field controls `compete`:

| 0.8 `completionType` | 1.0 `fork.compete` | Meaning                          |
|----------------------|--------------------|----------------------------------|
| `allOf` (default)    | `false`            | All branches must finish         |
| `atLeast`            | `true`             | First branch to finish wins      |

```yaml
# 0.8
name: ParallelExec
type: parallel
completionType: allOf
branches:
  - name: BranchA
    actions:
      - functionRef: { refName: doA }
  - name: BranchB
    actions:
      - functionRef: { refName: doB }

# 1.0
ParallelExec:
  fork:
    compete: false
    branches:
      - BranchA:
          do:
            - doA:
                call: doA
                with: {}
      - BranchB:
          do:
            - doB:
                call: doB
                with: {}
```

---

### `operation` → `do` / `fork`

The `actionMode` field determines the task type:

| 0.8 `actionMode`      | 1.0 task type | Structure                                      |
|-----------------------|---------------|------------------------------------------------|
| `sequential` (default)| `do`          | Actions in order inside a `do` task            |
| `parallel`            | `fork`        | Each action becomes its own branch (`compete: false`) |

Each action's `functionRef` becomes a `call` task keyed by `refName`.

```yaml
# 0.8 sequential
name: CallServices
type: operation
actionMode: sequential
actions:
  - name: stepOne
    functionRef: { refName: serviceA, arguments: { id: "${ .id }" } }
  - name: stepTwo
    functionRef: { refName: serviceB }

# 1.0
CallServices:
  do:
    - stepOne:
        call: serviceA
        with:
          id: "${ .id }"
    - stepTwo:
        call: serviceB
        with: {}
```

Actions with `subFlowRef` or `eventRef` are converted as described under "Action Conversion" below. Actions with none of `functionRef`, `subFlowRef` or `eventRef` emit a placeholder `set` task with a `_warning` property and a `WARNING / unsupported_feature` report entry.

---

### `event` → `do [ listen + set + groups ]`

The `exclusive` flag maps to the consumption strategy:

| 0.8 `exclusive` | 1.0 `listen.to` key | Meaning                                    |
|-----------------|---------------------|--------------------------------------------|
| `true` (default)| `any`               | First matching event triggers the state    |
| `false`         | `all`               | All listed events must arrive              |

Each `eventRef` in `onEvents` is resolved against the workflow's top-level `events` definitions to obtain the CloudEvent `type` string. If no definition is found, the `eventRef` name is used as-is.

**Structure.** The state becomes a `do` task:

1. `<State>Listen` — a `listen` task with `read: envelope`, `output.as: ${ {events: ., state: $input} }` and `export.as: ${ $output.events }`. The received CloudEvents are kept in `$context`, and the state data is carried across the wait.
2. `<State>Restore` — `set: ${ .state }` puts the state data back as the current data.
3. One group per `onEvents` entry that has `actions` or a merging `eventDataFilter`. A group is a `do` with an `if` of `${ any($context[]; .type == "<type>") }` (several `eventRefs` are OR-ed), so only the group of an event that actually arrived runs. With `exclusive: false` every group runs, so no `if` is emitted. A group starts with a `mergeEvents` `set` task (see below), then the converted actions (merged into the state data like in an operation state).

**Why not a `foreach`.** An earlier version used `listen.foreach` with `item: item` and guarded on `.item.type`. Running that on SDK 8 showed three problems: `.item` is `null` (the loop variable is `$item`, a jq variable), so the guard never matched and **no action ever ran**; the state data is not visible inside the `foreach`; and the `foreach`'s result replaced the state data. The structure above avoids all three.

**Event data (0.8 `eventDataFilter`).** 0.8 merges the payload of each consumed event into the state data: `data` selects part of the payload, `toStateData` the target element (top level by default), `useData: false` skips it. The `mergeEvents` task does this with the same merge function as for action results, for the events of that group's types. The filter is applied to the **payload only**, which is 0.8's default (`dataOnly: true`); an event definition with `dataOnly: false`, where the filter would also see the CloudEvent attributes, is not handled.

`stateDataFilter` `input`/`output` become `input.from`/`output.as` on the state's `do` task.

```yaml
# 0.8
name: WaitForApproval
type: event
onEvents:
  - eventRefs: [approvalEvent]
    eventDataFilter: { data: "${ .v }", toStateData: "${ .approval }" }
    actions:
      - functionRef: { refName: logApproval }

# 1.0 (merge function shortened to m)
WaitForApproval:
  do:
    - WaitForApprovalListen:
        listen:
          to: { any: [ { with: { type: com.example.approval.received } } ] }
          read: envelope
        output: { as: "${ {events: ., state: $input} }" }
        export: { as: "${ $output.events }" }
    - WaitForApprovalRestore:
        set: "${ .state }"
    - approvalevent:
        if: "${ any($context[]; .type == \"com.example.approval.received\") }"
        do:
          - mergeEvents:
              set: "${ def m(..); reduce ($context[] | select(.type == \"com.example.approval.received\")) as $e (.; ($e.data | (.v)) as $r | if $r == null then . else (.approval) |= m(.; $r) end) }"
          - logApproval:
              call: logApproval
              output: { as: "${ def m(..); m($input; (.)) }" }
```

**Verification.** `EventScenarioTest` (SDK 8 suite) migrates event states, publishes CloudEvents in-process through the SDK's in-memory event bus, and checks the data the workflow ends with: earlier data kept, only the matching group runs, payloads merged (also with `exclusive: false`), `useData: false` respected, `stateDataFilter.output` applied. Removing the restore step, the `if` guard or the `useData` handling each makes tests fail.

---

### `forEach` → `for`

| 0.8 field          | 1.0 field   | Notes                                                   |
|--------------------|-------------|---------------------------------------------------------|
| `inputCollection`  | `for.in`    | Collection expression; defaults to `${ .[] }` if absent |
| `iterationParam`   | `for.each`  | Iteration variable; defaults to `"item"` if absent      |
| `actions`          | `do`        | Each action converted via `util.convertAction()`        |
| `outputCollection` | —           | No 1.0 equivalent; dropped with `WARNING` report entry  |
| `batchSize`        | —           | No 1.0 equivalent; dropped with `WARNING` report entry  |

```yaml
# 0.8
name: ProcessOrders
type: forEach
inputCollection: "${ .orders }"
iterationParam: order
actions:
  - functionRef: { refName: processOrder, arguments: { id: "${ .order.id }" } }

# 1.0
ProcessOrders:
  for:
    each: order
    in: "${ .orders }"
  do:
    - processOrder:
        call: processOrder
        with:
          id: "${ .order.id }"
```

---

### `callback` → `do [ call + listen + switch ]`

A callback state is expanded into a three-step composite `do` task. A `high`-priority manual task is always added to the migration report asking the operator to verify the converted semantics.

**Steps:**

1. **call** (optional) — the outgoing `action` becomes a `call` task whose result is merged into the state data (see Data Flow).
2. **listen** — waits for the CloudEvent named by `eventRef`. The event `type` is resolved from the workflow's top-level `events` definitions; the `eventRef` name is used as-is if no definition is found. The task has `read: envelope` and an `output.as` that merges the event payload into the state data (`eventDataFilter`: `data`, `toStateData`, `useData`, applied to the payload only), so the data is not replaced by the received event.
3. **switch** — `callbackReceived` (`when: ${ true }`) → transition target; default → `end`. The listen filter already guarantees the event type, so the condition is always true.

An earlier version routed on `${ .type == "<type>" }`. On SDK 8 the data after a `listen` is an array of events, so that expression raised an expression error and **every callback state faulted at runtime**.

`stateDataFilter` `input`/`output` become `input.from`/`output.as` on the state's `do` task.

**Transition target resolution:**

| 0.8 state field            | 1.0 `then` value              |
|----------------------------|-------------------------------|
| `transition.nextState`     | Named next state              |
| `end` (any truthy value)   | `"end"`                       |
| Neither present            | `"TODO"` + `ERROR` report entry |

```yaml
# 0.8
name: RequestVitals
type: callback
action:
  name: sendVitalsRequest
  functionRef:
    refName: sendVitalsRequest
    arguments:
      patientId: "${ .patientId }"
eventRef: VitalsReceived
transition: ProcessVitals

# 1.0 (merge function shortened to m)
RequestVitals:
  do:
    - sendVitalsRequest:
        call: sendVitalsRequest
        with:
          patientId: "${ .patientId }"
        output: { as: "${ def m(..); m($input; (.)) }" }
    - RequestVitalsListen:
        listen:
          to: { any: [ { with: { type: com.hospital.vitals.received } } ] }
          read: envelope
        output: { as: "${ def m(..); . as $events | reduce $events[] as $e ($input; m(.; ($e.data | (.))) ) }" }
    - RequestVitalsRoute:
        switch:
          - callbackReceived:
              when: "${ true }"
              then: ProcessVitals
          - default:
              then: end
```

**Verification.** `EventScenarioTest` runs callback states on SDK 8 with a locally published event: earlier data kept, action run, payload merged, `useData: false` respected, and an event of another type does not complete the callback.

---

## Action Conversion (`util.convertAction`)

Used by `operation`, `forEach`, `event`, `parallel`, and `callback`. A `functionRef` action becomes a `call` task:

```yaml
# action with functionRef
- stepOne:
    call: myFunction
    with:
      argA: value1
      argB: value2
```

A `subFlowRef` action becomes `run: workflow`, and an `eventRef` action becomes `emit` (plus a `listen` for the result event). Only an action with none of `functionRef`, `subFlowRef` or `eventRef` emits a placeholder `set` task with `_warning: "unsupported action type"` and a `WARNING / unsupported_feature` report entry.

### `subFlowRef` → `run: workflow`

```yaml
# subFlowRef: { workflowId: child, version: '2.0', invoke: sync }
- child:
    run:
      await: true
      workflow:
        namespace: <the -n namespace>
        name: child
        version: 2.0.0
```

| 0.8 | 1.0 |
|---|---|
| `workflowId` | `run.workflow.name` |
| `version` | `run.workflow.version`, normalised to semver. When absent, `0.0.1` is used and an INFO is reported. A 1.0 runtime matches the sub-workflow id exactly, so a missing or `latest` version would not resolve. |
| *(migration namespace)* | `run.workflow.namespace` (the `-n` value; the child is assumed to be migrated into the same namespace) |
| `invoke: sync` (default) / `async` | `await: true` / `false` |
| `onParentComplete` | no 1.0 equivalent; reported (INFO) for async calls |

A bare string `subFlowRef: child` is the same as `{ workflowId: child }`.

### `eventRef` → `emit` (+ `listen`)

`triggerEventRef` is resolved against the top-level `events` to a CloudEvent `type`; `data` becomes `emit.event.with.data` and `contextAttributes` become extension attributes. With the default `invoke: sync` and a `resultEventRef`, the action becomes a `do` of two tasks, `<name>Emit` and `<name>Result` (a `listen` for the result event type, with `resultEventTimeout` as the task `timeout`). With `invoke: async`, or no `resultEventRef`, it is a single `emit`.

---

## Function Definitions (`FunctionDefs`)

A migrated action is `call: <refName>`. In 1.0 that name must be defined under `use.functions`, otherwise a runtime treats it as a URI and fails. 0.8 top-level `functions` are therefore migrated to `use.functions`:

| 0.8 function | 1.0 result |
|---|---|
| `type: rest` (default), `operation: <doc>#<operationId>` | `call: openapi` with `document.endpoint = <doc>` and `operationId` |
| `asyncapi`, `rpc`, `graphql`, `odata`, `expression`, `custom` | **Not emitted.** WARNING / `unsupported_feature`; define it manually. A 1.0 `asyncapi` call needs a `message`/`subscription` that only exist at call time in 0.8. |
| `operation` without `#<operationId>` | Not emitted; WARNING |
| `functions: <file>` / `events: <file>` (external definitions) | Loaded when the file exists relative to the workflow (`file://` prefix allowed; JSON or YAML; either a `functions:`/`events:` key or a bare array). http(s) references are never fetched. If the file cannot be read, a WARNING is reported and the calls will not resolve. The 0.8 SDK discards the reference, so `read()` restores it. |

If nothing can be migrated, no `use` block is written. Calls to a function that is not defined in the workflow stay unresolved by design; the tool does not invent definitions.

## Data Flow and Data Filters (`DataFlow`, `DataFilters`)

**The difference.** 0.8 keeps one accumulating *state data* document: every action result is merged into it, so later states still see earlier data. In 1.0 a task's output simply becomes the next task's input, so without help earlier data is lost. This was confirmed by running both forms on SDK 8 (a later task reading `.person.name` got `null` when the output was not merged).

**What the tool does.** In a *sequential operation state*, each `call` task gets an `output.as` that merges the result into `$input` using the 0.8 merge rules (objects merge key by key with the new value winning; arrays concatenate keeping unique elements). Plain jq `*` is not used, because it replaces arrays. The merge is a jq function inlined in the expression, since an expression cannot reference a shared definition, so each such task carries a long `output.as`.

| 0.8 | 1.0 |
|---|---|
| no filter | `output.as: ${ def m(..); m($input; (.)) }` |
| `actionDataFilter.results` | the selection merged instead of `.` |
| `actionDataFilter.toStateData` | the result is merged into that path (`.path \|= m(.; $r)`); `${ }` and bare jq are both accepted |
| `actionDataFilter.useResults: false` | `output.as: ${ $input }` |
| `actionDataFilter.fromStateData` | **not migrated** (WARNING): the task's expressions still see all state data |
| `stateDataFilter.input` / `output` (sequential operation state) | `input.from` / `output.as` on the state's `do` task |
| a result that selects nothing (`null`) | the data is left unchanged |

Every non-empty filter produces exactly one report entry: INFO when migrated, WARNING when not. An empty filter (`{}`) is not reported.

**Event and callback states** merge both their action results and the consumed event payload (`eventDataFilter`) into the state data; see their sections.

**Not migrated yet** (WARNING; the result replaces the data, as before):
- `parallel` operation states, `forEach` and `parallel` states: actions there are not merged, and a warning says so even when there is no filter.
- `stateDataFilter` on `parallel` operation, `forEach`, `parallel` and `switch` states.
- `eventDataFilter` on a `switch` state's `eventConditions` (the event-based switch is not data-merged).
- An event definition with `dataOnly: false`.
- `subFlowRef` and `eventRef` actions are not merged (they do not produce a call result).

**Verification.** `DataFlowScenarioTest` (SDK 8 suite) runs the expression the CLI generated for a one-action workflow on SDK 8's jq against data chosen by the test, including the 0.8 specification's own merge example, and was shown to fail when array concatenation, `toStateData` or `useResults` handling is broken. It stands a `set` task in for the call result, so it tests the generated expression and the filter mapping, not the HTTP call.

## forEach Loop Variable and Action Conditions (`LoopVariable`)

In 0.8 the `iterationParam` is a field of the data: with `iterationParam: item` the actions read `.item`. In 1.0 `for.each` names a jq **variable**, so the same value is `$item` and `.item` is `null` (verified on SDK 8: a loop body reading `.item` got `null`, reading `$item` got the item). Without a rewrite a migrated loop silently processes `null` on every iteration.

Inside a `forEach` state the tool therefore rewrites `.name` to `$name` in the action's `arguments`, event `data` and `condition`, and reports each action it changed (INFO). The rewrite only touches whole `${ }` expressions, leaves string literals alone, and does not touch a field access on something else (`.order.item`, `(.a).item`, `.items`, `.item_count`).

`iterationParam` written as an expression (`"${ .tx }"`, as in `process-transactions`) is reduced to its name (`tx`); one that cannot be reduced falls back to `item` with a WARNING.

An action `condition` becomes the task's `if` (after the loop-variable rewrite). A condition using `$CONST` is migrated but WARNED, since 0.8 `constants` are not migrated and the expression will not evaluate.

**Not done:** the rewrite is only applied in `forEach` states. A `.name` read of the loop variable in a `stateDataFilter` or `outputCollection` is not rewritten, and `outputCollection` is still dropped (WARNING).

**Verification.** `LoopVariableTest` covers the rewrite rules. `ForEachScenarioTest` (SDK 8 suite) runs the CLI's output for small forEach workflows on SDK 8, with `set` tasks in place of the calls, and was shown to fail when the rewrite or the condition mapping is disabled.

## Event Type Resolution

At the start of `buildDo()`, a `Map<String, String>` of `eventRef name → CloudEvent type` is built from the workflow's top-level `events` block. Both `Listen` and `Callback` transformers use this map to resolve symbolic event names to their CloudEvent `type` strings. If a name has no definition, the name itself is used as the type.

---

## ISO 8601 Duration Parsing

Used by the `sleep` → `wait` conversion. The regex `P(?:(\d+)Y)?(?:(\d+)M)?(?:(\d+)D)?(?:T(?:(\d+)H)?(?:(\d+)M)?(?:(\d+)S)?)?` is applied and each component is stored as a discrete `DurationInline` field. Years and months are folded into days (approximate: 1y = 365d, 1mo = 30d).

---

## Output Validation

After the converted file is written, `OutputValidator` (`src/main/java/org/openworkflow/migrationtool/validator/OutputValidator.java`) reads it back as a `JsonNode` and checks every translated element. Findings become `validation`-category issues in the migration report.

| Task type | Key checks                                                                 |
|-----------|---------------------------------------------------------------------------|
| `document`| `dsl` = `"1.0.0"`; `name`, `namespace` non-blank; `version` present       |
| `set`     | `set` field is a non-null object                                           |
| `wait`    | `wait` object present; at least one positive duration component            |
| `switch`  | Non-empty array; exactly one `default`; all non-default cases have `when`; all cases have `then`; no `TODO` placeholders |
| `call`    | `call` is a non-blank string; `with` (if present) is an object            |
| `for`     | `for.in` and `for.each` non-blank; `do` present and non-empty             |
| `fork`    | `fork.branches` non-empty array; `fork.compete` is a boolean              |
| `listen`  | `listen.to` has exactly one of `any`/`all`; array non-empty; each filter has `with.type` |
| `do`      | `do` array non-empty; recursively validated                               |

Validator findings are printed to stderr alongside converter output and contribute to `warnings_count`/`errors_count` in the report summary.

---

## Migration Report

Written alongside the converted file. Format is controlled by `--report-format` (`json` default, `markdown` also supported).

### `overall_status` values

| Value                    | Condition                                             |
|--------------------------|-------------------------------------------------------|
| `success`                | No errors, no warnings                                |
| `success_with_warnings`  | Warnings present, `--strict false` (default)          |
| `failed`                 | Warnings present and `--strict true`                  |
| `partial`                | One or more `ERROR`-severity issues                   |

### Issue categories

| Category               | Source                                                  |
|------------------------|---------------------------------------------------------|
| `expression_conversion`| EL `${ }` expression stripped; needs jq translation    |
| `state_transformation` | Transition/end missing on a state                       |
| `data_flow`            | Reserved for data mapping issues                        |
| `error_handling`       | Reserved for error/retry mapping issues                 |
| `authentication`       | Reserved for auth-related issues                        |
| `unsupported_feature`  | State type has no 1.0 equivalent; field was dropped     |
| `extension`            | Reserved for extension-related issues                   |
| `validation`           | Structural defect detected in the serialised output     |

Manual tasks (always `high` priority) are emitted for callback states to prompt human review of the converted composite flow.
