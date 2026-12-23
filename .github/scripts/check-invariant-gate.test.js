const assert = require('node:assert/strict')
const fs = require('node:fs')
const path = require('node:path')
const test = require('node:test')
const {
  REGISTRY_PATH,
  evaluate,
  isBugIssue,
  parseDeclaration,
  parseRegistrations,
  parseRegistry,
  run,
} = require('./check-invariant-gate')

const GATE_PATH = 'app/src/test/java/dev/ipf/whitenoise/android/state/StalenessGuardCoverageTest.kt'
const REGISTRY = [
  '<!-- invariant-gates:start -->',
  '| Gate | Invariant | Owning primitive or boundary |',
  '| --- | --- | --- |',
  `| [\`StalenessGuardCoverageTest\`](../${GATE_PATH}) | Latest wins. | Guard |`,
  '<!-- invariant-gates:end -->',
].join('\n')
const registry = parseRegistry(REGISTRY)
const bug = { number: 7, issueType: { name: 'Bug' }, labels: { nodes: [{ name: 'bug' }] } }
const feature = { number: 8, issueType: { name: 'Feature' }, labels: { nodes: [{ name: 'enhancement' }] } }
const productionFile = { filename: 'app/src/main/java/dev/ipf/whitenoise/android/state/AppState.kt', status: 'modified' }

/** Evaluates one fixture pull request against the fixture registry. */
function gate({ closingIssues = [bug], files = [productionFile], body = 'Summary' } = {}) {
  return evaluate({ closingIssues, files, body, registry })
}

test('parses gate names and repository-relative paths from the registry table', () => {
  assert.deepEqual([...registry], [['StalenessGuardCoverageTest', GATE_PATH]])
  assert.equal(parseRegistry('| [`Outside`](../x/OutsideCoverageTest.kt) | a | b |').size, 0)
})

test('reads the checked-in gate records the JVM consistency test validates', () => {
  const root = path.join(__dirname, '..', '..')
  const directory = path.join(root, 'docs', 'invariant-gates')
  const documents = fs.readdirSync(directory).map(name => {
    const record = path.join(directory, name)
    const info = fs.lstatSync(record)
    assert.ok(info.isFile() && (info.mode & 0o111) === 0, `${name}: gate record must be a non-executable regular file`)
    return [name, fs.readFileSync(record, 'utf8')]
  })
  const gates = parseRegistrations(fs.readFileSync(path.join(root, REGISTRY_PATH), 'utf8'), documents)
  assert.equal(gates.size, documents.length)
  assert.ok(gates.size > 0)
  for (const [name, file] of gates) assert.ok(file.endsWith(`/${name}.kt`), `${name} -> ${file}`)
})

test('treats an issue as a bug by native type or by the bug label', () => {
  assert.equal(isBugIssue(bug), true)
  assert.equal(isBugIssue({ issueType: { name: 'Task' }, labels: { nodes: [{ name: 'bug' }] } }), true)
  assert.equal(isBugIssue({ issueType: { name: 'Bug' }, labels: { nodes: [] } }), true)
  assert.equal(isBugIssue(feature), false)
  assert.equal(isBugIssue({ issueType: null, labels: { nodes: [] } }), false)
})

test('fails a bug fix that neither changes, names nor exempts a gate', () => {
  const outcome = gate()
  assert.equal(outcome.status, 'fail')
  assert.match(outcome.message, /closes bug #7 but neither changes a registered invariant gate/)
})

test('passes a bug fix that changes a registered gate', () => {
  const outcome = gate({ files: [productionFile, { filename: GATE_PATH, status: 'modified' }] })
  assert.deepEqual(outcome, {
    status: 'pass',
    message: 'Bug fix changes registered invariant gate(s): StalenessGuardCoverageTest.',
  })
})

test('does not count a removed gate file as a gate change', () => {
  assert.equal(gate({ files: [{ filename: GATE_PATH, status: 'removed' }] }).status, 'fail')
})

test('passes a bug fix that names an already-applicable registered gate', () => {
  const outcome = gate({ body: 'Summary\n\nInvariant gate: `StalenessGuardCoverageTest`.' })
  assert.equal(outcome.status, 'pass')
  assert.match(outcome.message, /names registered invariant gate\(s\): StalenessGuardCoverageTest/)
})

test('passes a bug fix with each allowed exemption reason and an explanation', () => {
  for (const reason of ['one-off', 'upstream', 'non-production']) {
    const outcome = gate({ body: `Invariant gate exemption: ${reason} — a reason reviewers can challenge` })
    assert.equal(outcome.status, 'pass', reason)
    assert.match(outcome.message, new RegExp(`exemption: ${reason}`))
  }
})

test('fails an unregistered gate name, an unknown reason, none, or a bare reason', () => {
  const bodies = [
    'Invariant gate: MissingCoverageTest',
    'Invariant gate: none',
    'Invariant gate exemption: none',
    'Invariant gate exemption: trivial — it was small anyway',
    'Invariant gate exemption: one-off',
  ]
  for (const body of bodies) assert.equal(gate({ body }).status, 'fail', body)
})

test('fails an invalid declaration even when a registered gate also changed', () => {
  const outcome = gate({ files: [{ filename: GATE_PATH, status: 'added' }], body: 'Invariant gate: Typo' })
  assert.equal(outcome.status, 'fail')
  assert.match(outcome.message, /"Typo" is not a gate registered/)
})

test('ignores declarations hidden in comments, code fences or split lines', () => {
  const hidden = [
    '<!-- Invariant gate: StalenessGuardCoverageTest -->',
    '```\nInvariant gate exemption: upstream — owned by the engine\n```',
    'Invariant gate:\nStalenessGuardCoverageTest',
    'Note that invariant gate: StalenessGuardCoverageTest applies',
  ]
  for (const body of hidden) assert.equal(gate({ body }).status, 'fail', body)
  assert.deepEqual(parseDeclaration('Invariant gate: A, B').gates, ['A', 'B'])
})

test('keeps a declaration hidden behind a shorter or annotated inner fence', () => {
  const hidden = [
    '````md\n```kotlin\nInvariant gate: StalenessGuardCoverageTest\n```\n````',
    '````\n``` not a closer\nInvariant gate: StalenessGuardCoverageTest\n````',
    '~~~~\n~~~ trailing text\nInvariant gate: StalenessGuardCoverageTest',
    '```\nInvariant gate: StalenessGuardCoverageTest\n~~~',
  ]
  for (const body of hidden) assert.equal(gate({ body }).status, 'fail', body)
  const closed = '````\n```\ninner\n```\n````\n\nInvariant gate: StalenessGuardCoverageTest'
  assert.equal(gate({ body: closed }).status, 'pass')
})

test('ignores fences inside comments without interpreting comments inside fenced code', () => {
  const visible = [
    '<!--\n```\n-->\nInvariant gate: StalenessGuardCoverageTest',
    '<!--\n~~~~\n-->\nInvariant gate: StalenessGuardCoverageTest',
    '<!-- ``` -->\nInvariant gate: StalenessGuardCoverageTest',
  ]
  for (const body of visible) assert.equal(gate({ body }).status, 'pass', body)
  const literalComment = [
    '```\n<!--\n```\nInvariant gate: StalenessGuardCoverageTest\n-->',
    '```\n<!--\n```\nInvariant gate: StalenessGuardCoverageTest',
  ]
  // These declarations follow a closed code fence: its comment opener was literal code.
  for (const body of literalComment) assert.equal(gate({ body }).status, 'pass', body)
  assert.equal(gate({ body: '<!--\n```\nInvariant gate: StalenessGuardCoverageTest\n-->' }).status, 'fail')
  assert.equal(gate({ body: '```\n<!--\nInvariant gate: StalenessGuardCoverageTest\n-->\n```' }).status, 'fail')
})

test('keeps a declaration after a comment opener GitHub shows as literal text', () => {
  const visible = [
    'Treat the `<!--` opener as code.\nInvariant gate: StalenessGuardCoverageTest',
    'Strip `<!--` and `-->` markers.\nInvariant gate: StalenessGuardCoverageTest',
    'A literal <!-- opener never closes.\n\nInvariant gate: StalenessGuardCoverageTest',
    'A literal <!-- opener.\nInvariant gate: StalenessGuardCoverageTest\n\n<!-- generated -->',
  ]
  for (const body of visible) assert.equal(gate({ body }).status, 'pass', body)
  const hidden = [
    'Summary <!--\nInvariant gate: StalenessGuardCoverageTest\n-->',
    'Summary <!-- note\nInvariant gate exemption: upstream — owned by MDK entirely --> done',
  ]
  for (const body of hidden) assert.equal(gate({ body }).status, 'fail', body)
})

test('run fetches the head registry for a Bug found by paginating closing issues and labels', async () => {
  const pages = [
    { nodes: [feature], pageInfo: { hasNextPage: true, endCursor: 'page-2' } },
    {
      nodes: [{
        number: 9,
        repository: { owner: { login: 'marmot' }, name: 'base' },
        issueType: { name: 'Task' },
        labels: { nodes: [{ name: 'area' }], pageInfo: { hasNextPage: true } },
      }],
      pageInfo: { hasNextPage: false, endCursor: null },
    },
  ]
  const cursors = []
  const labelRequests = []
  const registryRequests = []
  const failures = []
  const github = {
    graphql: async (_query, variables) => {
      if (variables.legacy) {
        assert.equal(labelRequests.length, 1)
        registryRequests.push(variables)
        return { repository: { legacy: null, records: { entries: [treeEntry()] } } }
      }
      cursors.push(variables.after)
      const closingIssuesReferences = pages[cursors.length - 1]
      return { repository: { pullRequest: { body: 'Summary', headRefOid: 'head-sha', closingIssuesReferences } } }
    },
    paginate: async (method, request) => {
      if (method !== github.rest.issues.listLabelsOnIssue) return [productionFile]
      labelRequests.push(request)
      return [{ name: 'area' }, { name: 'bug' }]
    },
    rest: { pulls: { listFiles: () => {} }, issues: { listLabelsOnIssue: () => {} } },
  }
  const context = { payload: { pull_request: { number: 42 } }, repo: { owner: 'marmot', repo: 'base' } }
  const core = { info: () => {}, setFailed: message => failures.push(message) }

  const outcome = await run({ github, context, core })

  assert.deepEqual(cursors, [null, 'page-2'])
  assert.deepEqual(labelRequests, [{ owner: 'marmot', repo: 'base', issue_number: 9, per_page: 100 }])
  assert.deepEqual(registryRequests, [
    { owner: 'marmot', repo: 'base', legacy: 'head-sha:' + REGISTRY_PATH, records: 'head-sha:docs/invariant-gates' },
  ])
  assert.equal(outcome.status, 'fail')
  assert.match(failures[0], /closes bug #9/)
})

test('does not apply to feature-only pull requests or pull requests without closing issues', () => {
  assert.equal(gate({ closingIssues: [feature] }).status, 'not-applicable')
  assert.equal(gate({ closingIssues: [] }).status, 'not-applicable')
  assert.equal(gate({ closingIssues: [feature, bug] }).status, 'fail')
})

/** Runs the workflow entry point against a stubbed GitHub client and records the job outcome. */
async function runWith({ closingIssues, files, body }) {
  const failures = []
  const infos = []
  const github = {
    graphql: async (_query, variables) => {
      assert.deepEqual(variables, { owner: 'marmot', repo: 'base', number: 42, after: null })
      return { repository: { pullRequest: { body, closingIssuesReferences: { nodes: closingIssues } } } }
    },
    paginate: async () => files,
    rest: { pulls: { listFiles: () => {} } },
  }
  const context = { payload: { pull_request: { number: 42 } }, repo: { owner: 'marmot', repo: 'base' } }
  const core = { info: message => infos.push(message), setFailed: message => failures.push(message) }
  await run({ github, context, core, registryMarkdown: REGISTRY })
  return { failures, infos }
}

test('run fails the job for an omitted declaration and passes once the live description declares one', async () => {
  const omitted = await runWith({ closingIssues: [bug], files: [productionFile], body: 'Summary' })
  assert.equal(omitted.failures.length, 1)

  const declared = await runWith({
    closingIssues: [bug],
    files: [productionFile],
    body: 'Summary\n\nInvariant gate exemption: upstream — enforced by the engine',
  })
  assert.deepEqual(declared.failures, [])
  assert.match(declared.infos[0], /exemption: upstream/)
})

test('run passes a feature-only pull request without a declaration', async () => {
  const outcome = await runWith({ closingIssues: [feature], files: [productionFile], body: '' })
  assert.deepEqual(outcome.failures, [])
  assert.match(outcome.infos[0], /No closing issue is a bug/)
})

test('registers only gates that live in a test source set', () => {
  const outside = [
    '<!-- invariant-gates:start -->',
    '| [`MainActivity`](../app/src/main/java/dev/ipf/whitenoise/android/MainActivity.kt) | Rule. | Owner |',
    '| [`Script`](../.github/scripts/check-invariant-gate.js) | Rule. | Owner |',
    '| [`EscapeCoverageTest`](../app/src/test/../main/EscapeCoverageTest.kt) | Rule. | Owner |',
    '| [`DeviceCoverageTest`](../app/src/androidTest/java/dev/ipf/DeviceCoverageTest.kt) | Rule. | Owner |',
    '<!-- invariant-gates:end -->',
  ].join('\n')
  const gates = parseRegistry(outside)
  assert.deepEqual([...gates.keys()], ['DeviceCoverageTest'])
  const mainFile = { filename: 'app/src/main/java/dev/ipf/whitenoise/android/MainActivity.kt', status: 'modified' }
  assert.equal(evaluate({ closingIssues: [bug], files: [mainFile], body: '', registry: gates }).status, 'fail')
  const named = evaluate({ closingIssues: [bug], files: [], body: 'Invariant gate: MainActivity', registry: gates })
  assert.equal(named.status, 'fail')
})

test('ignores declarations GitHub does not render as visible text', () => {
  const hidden = [
    '[x]: https://example.com "\nInvariant gate exemption: one-off — hidden from reviewers\n"',
    "[x]:\n  https://example.com\n  '\nInvariant gate exemption: one-off — hidden from reviewers\n'",
    '[x]: https://example.com (\nInvariant gate exemption: one-off — hidden from reviewers\n)',
    'See <a title="\nInvariant gate exemption: one-off — hidden from reviewers\n">x</a>',
    "<img alt='\nInvariant gate exemption: one-off — hidden from reviewers\n' src=x>",
  ]
  for (const body of hidden) assert.equal(gate({ body }).status, 'fail', body)
})

test('keeps declarations GitHub shows after script or style text', () => {
  const visible = [
    'The example is `<script>`.\n\nInvariant gate: StalenessGuardCoverageTest',
    'The example is `<style>`.\n\nInvariant gate: StalenessGuardCoverageTest',
    // GitHub's tag filter shows even a real script or style block as literal text.
    '<script>\nInvariant gate exemption: upstream — owned and enforced by MDK\n</script>',
    '<style>\nInvariant gate exemption: upstream — owned and enforced by MDK\n</style>',
  ]
  for (const body of visible) assert.equal(gate({ body }).status, 'pass', body)
})

test('keeps declarations that GitHub renders next to HTML or link definitions', () => {
  const visible = [
    '<details>\n<summary>Gate</summary>\n\nInvariant gate exemption: upstream — owned and enforced by MDK\n</details>',
    '[x]: https://example.com "title"\nInvariant gate exemption: upstream — owned and enforced by MDK',
    '<br>\nInvariant gate exemption: upstream — owned and enforced by MDK',
  ]
  for (const body of visible) assert.equal(gate({ body }).status, 'pass', body)
})

test('requires ten visible, non-punctuation characters in an exemption explanation', () => {
  const empty = [
    'Invariant gate exemption: upstream ​​​​​​​​​​​',
    'Invariant gate exemption: upstream — ..........',
    'Invariant gate exemption: upstream — ⁠­　  — ---- !!!! ????',
    'Invariant gate exemption: upstream — a b c d e f g',
  ]
  for (const body of empty) assert.equal(gate({ body }).status, 'fail', JSON.stringify(body))
  assert.equal(gate({ body: 'Invariant gate exemption: upstream — MDK owns this rule' }).status, 'pass')
})

test('reads CRLF descriptions and short HTML comments the way GitHub renders them', () => {
  const crlf = 'Summary\r\n\r\n```\r\ncode\r\n```\r\n\r\nInvariant gate exemption: upstream — owned by MDK entirely\r\n'
  assert.equal(gate({ body: crlf }).status, 'pass')
  for (const opener of ['<!-->', '<!--->']) {
    const body = `${opener}\nInvariant gate exemption: upstream — owned by MDK entirely`
    assert.equal(gate({ body }).status, 'pass', opener)
  }
})

test('accepts an explanation or a link after a named gate', () => {
  const bodies = [
    'Invariant gate: StalenessGuardCoverageTest — it already enforces latest-wins publication',
    'Invariant gate: [StalenessGuardCoverageTest](docs/invariant-gates.md)',
    'Invariant gate: `StalenessGuardCoverageTest` - extended with the new call site',
  ]
  for (const body of bodies) assert.equal(gate({ body }).status, 'pass', body)
  assert.deepEqual(parseDeclaration('Invariant gate: A, B — both apply').gates, ['A', 'B'])
})

const recordName = 'StalenessGuardCoverageTest.md'
const record = [
  '# StalenessGuardCoverageTest', '', '[Test](../../' + GATE_PATH + ')', '',
  '## Invariant', '', 'Latest wins.', '', '## Owning primitive or boundary', '', 'Guard', '',
].join('\n')

function blob(text, fields = {}) {
  return { text, isBinary: false, isTruncated: false, ...fields }
}

function treeEntry(text = record, fields = {}) {
  return { name: recordName, mode: 0o100644, type: 'blob', object: blob(text), ...fields }
}

async function runWithRef({
  legacy = null,
  entries = null,
  files = [productionFile],
  body = 'Invariant gate: StalenessGuardCoverageTest',
  closingIssues = [{ ...bug, labels: { nodes: [] } }],
  registryError,
} = {}) {
  const requests = []
  const github = {
    graphql: async (_query, variables) => {
      requests.push(variables)
      if (variables.legacy) {
        if (registryError) throw registryError
        return { repository: { legacy, records: entries === null ? null : { entries } } }
      }
      const pullRequest = {
        body,
        headRefOid: 'head-sha',
        closingIssuesReferences: { nodes: closingIssues },
      }
      return { repository: { pullRequest } }
    },
    paginate: async () => files,
    rest: { pulls: { listFiles: () => {} } },
  }
  const context = { payload: { pull_request: { number: 42 } }, repo: { owner: 'marmot', repo: 'base' } }
  const core = { info: () => {}, setFailed: () => {} }
  return { outcome: await run({ github, context, core }), requests }
}

test('skips the registry request when there is no closing Bug', async () => {
  const registryError = new Error('invariant registry request timed out')
  for (const closingIssues of [[], [feature]]) {
    const { outcome, requests } = await runWithRef({ closingIssues, registryError })
    assert.equal(outcome.status, 'not-applicable')
    assert.deepEqual(requests, [{ owner: 'marmot', repo: 'base', number: 42, after: null }])
  }
})

test('propagates a Bug registry request failure', async () => {
  const registryError = new Error('invariant registry request timed out')
  await assert.rejects(runWithRef({ registryError }), { message: registryError.message })
})

test('loads either gate format in one data request pinned to the live head', async () => {
  for (const data of [{ legacy: blob(REGISTRY) }, { entries: [treeEntry()] }]) {
    const { outcome, requests } = await runWithRef(data)
    assert.equal(outcome.status, 'pass')
    assert.deepEqual(requests, [
      { owner: 'marmot', repo: 'base', number: 42, after: null },
      { owner: 'marmot', repo: 'base', legacy: 'head-sha:' + REGISTRY_PATH, records: 'head-sha:docs/invariant-gates' },
    ])
  }
})

test('leaves the name unregistered when the head has no registry', async () => {
  const { outcome } = await runWithRef()
  assert.match(outcome.message, /not a gate registered/)
})

test('credits a changed test from a gate record and requires a declaration for a record-only edit', async () => {
  const entries = [treeEntry()]
  for (const [file, status] of [
    [{ filename: GATE_PATH, status: 'modified' }, 'pass'],
    [{ filename: GATE_PATH, status: 'removed' }, 'fail'],
    [{ filename: 'docs/invariant-gates/' + recordName, status: 'added' }, 'fail'],
  ]) {
    const { outcome } = await runWithRef({ entries, files: [productionFile, file], body: '' })
    assert.equal(outcome.status, status)
  }
})

test('refuses unreadable, malformed and ambiguous gate records', async () => {
  for (const entry of [
    treeEntry(record, { mode: 0o120000 }),
    treeEntry(record, { object: blob(record, { isTruncated: true }) }),
    treeEntry(record, { object: blob(record, { isBinary: true }) }),
    treeEntry(record.replace('# StalenessGuardCoverageTest', '# DifferentCoverageTest')),
    treeEntry(record.replace(GATE_PATH, 'app/src/test/../main/StalenessGuardCoverageTest.kt')),
    treeEntry(record.replace('Guard\n', '  \n')),
  ]) {
    await assert.rejects(runWithRef({ entries: [entry] }), /invariant (gate record|registry text)/)
  }
  await assert.rejects(runWithRef({ legacy: blob(REGISTRY), entries: [treeEntry()] }), /Duplicate invariant gate/)
})
