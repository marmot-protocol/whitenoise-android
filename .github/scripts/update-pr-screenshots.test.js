const assert = require('node:assert/strict')
const test = require('node:test')
const {
  isUiFile,
  isMissingVisualCoverage,
  declaresNoVisualChanges,
  renderSection,
  replaceSection,
  run,
} = require('./update-pr-screenshots')

const pr = {
  base: { repo: { full_name: 'marmot/base' }, sha: 'base-sha' },
  head: { repo: { full_name: 'contributor/fork' }, sha: 'head-sha' },
}

test('recognizes UI-affecting files', () => {
  assert.equal(isUiFile('app/src/main/java/dev/ipf/whitenoise/android/ui/Screen.kt'), true)
  assert.equal(isUiFile('app/src/main/res/values/strings.xml'), true)
  assert.equal(isUiFile('app/src/main/java/dev/ipf/whitenoise/android/core/Model.kt'), false)
})

test('renders fork-safe before and after links for modified snapshots', () => {
  const section = renderSection(pr, [{
    filename: 'app/src/test/snapshots/chat light.png',
    status: 'modified',
  }])
  assert.match(section, /marmot\/base\/blob\/base-sha\/app\/src\/test\/snapshots\/chat%20light\.png\?raw=1/)
  assert.match(section, /contributor\/fork\/blob\/head-sha\/app\/src\/test\/snapshots\/chat%20light\.png\?raw=1/)
})

test('warns when UI code changes without a baseline update', () => {
  const section = renderSection(pr, [{
    filename: 'app/src/main/java/dev/ipf/whitenoise/android/ui/Screen.kt',
    status: 'modified',
  }])
  assert.match(section, /UI-affecting files changed/)
})

test('requires a committed baseline for UI-affecting changes', () => {
  assert.equal(isMissingVisualCoverage([{
    filename: 'app/src/main/java/dev/ipf/whitenoise/android/ui/Screen.kt',
    status: 'modified',
  }]), true)
  assert.equal(isMissingVisualCoverage([{
    filename: 'app/src/main/java/dev/ipf/whitenoise/android/ui/Screen.kt',
    status: 'modified',
  }, {
    filename: 'app/src/test/snapshots/screen.png',
    status: 'modified',
  }]), false)
  assert.equal(isMissingVisualCoverage([{
    filename: 'app/src/test/snapshots/obsolete.png',
    status: 'removed',
  }]), true)
  assert.equal(isMissingVisualCoverage([{
    filename: 'app/src/main/java/dev/ipf/whitenoise/android/core/Model.kt',
    status: 'modified',
  }]), false)
})

test('renders the exact head provenance with snapshot evidence', () => {
  const section = renderSection(pr, [{
    filename: 'app/src/test/snapshots/screen.png',
    status: 'added',
  }])
  assert.match(section, /baselines at head `head-sha`/)
  assert.match(section, /\| Current \|/)
})

test('keeps a large gallery publishable while retaining every changed baseline name', () => {
  const files = Array.from({ length: 500 }, (_, index) => ({
    filename: `app/src/test/snapshots/screen_${String(index).padStart(3, '0')}.png`,
    status: 'modified',
  }))
  const section = renderSection(pr, files)
  assert.ok(section.length < 50_000)
  assert.equal((section.match(/!\[After:/g) || []).length, 4)
  assert.match(section, /Showing 4 of 500 changed baselines/)
  assert.match(section, /contributor\/fork\/tree\/head-sha\/app\/src\/test\/snapshots/)
  for (const file of files) {
    assert.ok(section.includes(`- ${file.filename.slice('app/src/test/snapshots/'.length)} (modified)`))
  }
})

test('bounds the name list for thousands of long baseline paths', () => {
  const section = renderSection(pr, Array.from({ length: 3000 }, (_, index) => ({
    filename: `app/src/test/snapshots/${'long_baseline_name_'.repeat(12)}${index}.png`,
    status: 'modified',
  })))
  assert.ok(section.length < 50_000)
  assert.match(section, /Showing 4 of 3000 changed baselines/)
  assert.doesNotMatch(section, /Files changed/)
  assert.match(section, /git diff --name-status/)
  assert.match(section, /contributor\/fork\/tree\/head-sha\/app\/src\/test\/snapshots/)
})

test('updates the description before failing a UI change with no baseline', async () => {
  const updates = []
  const failures = []
  const github = {
    paginate: async () => [{
      filename: 'app/src/main/java/dev/ipf/whitenoise/android/ui/Screen.kt',
      status: 'modified',
    }],
    rest: {
      pulls: {
        listFiles: () => {},
        get: async () => ({ data: { ...pr, number: 42, body: 'Summary' } }),
        update: async request => updates.push(request),
      },
      issues: {},
    },
  }
  const context = {
    payload: { pull_request: { ...pr, number: 42, body: 'Summary' } },
    repo: { owner: 'marmot', repo: 'base' },
  }
  const core = {
    info: () => {},
    warning: () => {},
    setFailed: message => failures.push(message),
  }

  await run({ github, context, core })

  assert.equal(updates.length, 1)
  assert.match(updates[0].body, /UI-affecting files changed/)
  assert.equal(failures.length, 1)
  assert.match(failures[0], /committed Roborazzi screenshot baseline/)
})

test('recognizes the declared behavioral opt-out', () => {
  assert.equal(declaresNoVisualChanges('Summary\n\nVisual changes: none (behavioral timing fix)'), true)
  assert.equal(declaresNoVisualChanges('visual changes: NONE'), true)
  assert.equal(declaresNoVisualChanges('Summary with visual changes: none inline'), false)
  assert.equal(declaresNoVisualChanges('Visual changes: two screenshots'), false)
  assert.equal(declaresNoVisualChanges(''), false)
  assert.equal(declaresNoVisualChanges(null), false)
  assert.equal(declaresNoVisualChanges('<!-- Visual changes: none -->'), false)
  assert.equal(declaresNoVisualChanges('```\nVisual changes: none\n```'), false)
  assert.equal(declaresNoVisualChanges('~~~\nVisual changes: none\n~~~'), false)
  assert.equal(declaresNoVisualChanges('~~~\nVisual changes: none'), false)
  assert.equal(declaresNoVisualChanges('Visual changes:\nnone'), false)
  assert.equal(declaresNoVisualChanges('<!-- hidden -->\nVisual changes: none'), true)
  assert.equal(declaresNoVisualChanges('```js\ncode\n```\n\nVisual changes: none (behavioral)'), true)
})

test('accepts a UI change with no baseline when the description declares no visual changes', async () => {
  const updates = []
  const failures = []
  const body = 'Summary\n\nVisual changes: none'
  const github = {
    paginate: async () => [{
      filename: 'app/src/main/java/dev/ipf/whitenoise/android/ui/Screen.kt',
      status: 'modified',
    }],
    rest: {
      pulls: {
        listFiles: () => {},
        get: async () => ({ data: { ...pr, number: 42, body } }),
        update: async request => updates.push(request),
      },
      issues: {},
    },
  }
  const context = {
    payload: { pull_request: { ...pr, number: 42, body } },
    repo: { owner: 'marmot', repo: 'base' },
  }
  const core = {
    info: () => {},
    warning: () => {},
    setFailed: message => failures.push(message),
  }

  await run({ github, context, core })

  assert.equal(updates.length, 1)
  assert.match(updates[0].body, /declares "Visual changes: none"/)
  assert.equal(failures.length, 0)
})

test('comment fallback remains blocking when the description cannot be edited', async () => {
  const comments = []
  const failures = []
  const github = {
    paginate: async method => method.name === 'listFiles'
      ? [{
          filename: 'app/src/main/java/dev/ipf/whitenoise/android/ui/Screen.kt',
          status: 'modified',
        }]
      : [],
    rest: {
      pulls: {
        listFiles: function listFiles() {},
        get: async () => ({ data: { ...pr, number: 42, body: 'Summary' } }),
        update: async () => { throw new Error('description edits disabled') },
      },
      issues: {
        listComments: function listComments() {},
        createComment: async request => comments.push(request),
        updateComment: async () => {},
      },
    },
  }
  const context = {
    payload: { pull_request: { ...pr, number: 42, body: 'Summary' } },
    repo: { owner: 'marmot', repo: 'base' },
  }
  const core = {
    info: () => {},
    warning: () => {},
    setFailed: message => failures.push(message),
  }

  await run({ github, context, core })

  assert.equal(comments.length, 1)
  assert.match(comments[0].body, /UI-affecting files changed/)
  assert.equal(failures.length, 1)
})

test('replaces the generated section without changing surrounding text', () => {
  const body = 'Intro\n\n<!-- pr-screenshots:start -->\nold\n<!-- pr-screenshots:end -->\n\nFooter'
  assert.equal(
    replaceSection(body, '<!-- pr-screenshots:start -->\nnew\n<!-- pr-screenshots:end -->'),
    'Intro\n\n<!-- pr-screenshots:start -->\nnew\n<!-- pr-screenshots:end -->\n\nFooter',
  )
})

/** Run the large PR path with separate merge-base and target commits. */
async function renderComparison(before, after, { truncated = false, listed } = {}) {
  const updates = []
  const failures = []
  const github = {
    paginate: async () => listed ?? assert.fail('listFiles cannot return this diff'),
    rest: {
      pulls: {
        get: async () => ({ data: { ...pr, changed_files: listed?.length ?? 6511, number: 42, body: 'Release' } }),
        update: async request => updates.push(request.body),
      },
      repos: {
        compareCommitsWithBasehead: async ({ basehead }) => {
          assert.equal(basehead, 'base-sha...head-sha')
          return { data: { merge_base_commit: { sha: 'common-sha', commit: { tree: { sha: 'common' } } } } }
        },
      },
      git: {
        getCommit: async ({ commit_sha }) => {
          assert.equal(commit_sha, 'head-sha')
          return { data: { tree: { sha: 'candidate' } } }
        },
        getTree: async ({ tree_sha, recursive }) => {
          assert.equal(recursive, '1')
          assert.ok(['common', 'candidate'].includes(tree_sha))
          const paths = tree_sha === 'common' ? before : after
          const tree = Object.entries(paths).map(([path, sha]) => ({ type: 'blob', path, sha }))
          return { data: { tree, truncated: truncated && tree_sha === 'candidate' } }
        },
      },
    },
  }
  const context = { payload: { pull_request: { number: 42 } }, repo: { owner: 'marmot', repo: 'base' } }
  context.runId = 345
  let summary = ''
  const core = {
    info: () => {},
    setFailed: message => failures.push(message),
    summary: { addRaw: value => ({ write: async () => { summary = value } }) },
  }
  await run({ github, context, core })
  return { body: updates[0], failures, summary }
}

test('large releases compare the merge base to the head and show only changed baselines', async () => {
  const screen = 'app/src/test/snapshots/settings.png'
  const kept = 'app/src/test/snapshots/unchanged.png'
  const { body, failures } = await renderComparison(
    { [screen]: 'old', [kept]: 'same' },
    { [screen]: 'new', [kept]: 'same' },
  )
  assert.deepEqual(failures, [])
  assert.match(body, /settings\.png/)
  assert.doesNotMatch(body, /unchanged\.png/)
  assert.match(body, /base\/blob\/common-sha\/app/)
  assert.doesNotMatch(body, /base-sha/)
})

test('large releases with only removed baselines still fail coverage', async () => {
  const { failures, body } = await renderComparison({ 'app/src/test/snapshots/gone.png': 'old' }, {})
  assert.match(body, /gone\.png/)
  assert.equal(failures.length, 1)
})

test('incomplete tree metadata cannot pass the large PR check', async () => {
  await assert.rejects(renderComparison({}, {}, { truncated: true }), /truncated/i)
})

test('large releases still detect UI changes beyond the file limit without counting unchanged PNGs', async () => {
  const before = { 'app/src/test/snapshots/same.png': 'unchanged' }
  const { failures } = await renderComparison(before, { ...before, 'app/src/main/res/values/strings.xml': 'new' })
  assert.equal(failures.length, 1)
})

test('large documentation changes do not require a screenshot', async () => {
  const { failures } = await renderComparison({}, { 'docs/guide.md': 'new' })
  assert.deepEqual(failures, [])
})

test('the full overflow list includes removals and links to the run summary', async () => {
  const prefix = 'app/src/test/snapshots/'
  const after = Object.fromEntries(Array.from({ length: 1200 }, (_, i) => [prefix + 'screen_' + i + '.png', 'new']))
  const { body, summary } = await renderComparison({ [prefix + 'gone.png']: 'old' }, after)
  assert.doesNotMatch(body, /Files changed/)
  assert.match(body, /marmot\/base\/actions\/runs\/345/)
  assert.match(body, /common-sha.*head-sha/)
  assert.match(summary, /gone\.png.*removed/)
  assert.match(summary, /screen_1199\.png.*added/)
  assert.equal(summary.split('\n').filter(line => line.includes('.png')).length, 1201)
})

test('a list larger than the step summary keeps the exact local comparison without a dead link', async () => {
  const after = Object.fromEntries(Array.from({ length: 5000 }, (_, i) =>
    ['app/src/test/snapshots/' + 'x'.repeat(210) + i + '.png', 'new']))
  const { body, summary } = await renderComparison({}, after)
  assert.equal(summary, '')
  assert.doesNotMatch(body, /actions\/runs|Files changed/)
  assert.match(body, /git diff --name-status --no-renames common-sha\.\.\.head-sha/)
})

test('a small PR uses the merge base for the original image after a rename', async () => {
  const listed = [{
    filename: 'app/src/test/snapshots/new.png',
    previous_filename: 'app/src/test/snapshots/old.png',
    status: 'renamed',
  }]
  const { body } = await renderComparison({}, {}, { listed })
  assert.match(body, /common-sha\/app\/src\/test\/snapshots\/old\.png/)
  assert.match(body, /head-sha\/app\/src\/test\/snapshots\/new\.png/)
  assert.doesNotMatch(body, /base-sha/)
})
