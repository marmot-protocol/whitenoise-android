// Bug-fix invariant gate. A pull request that closes a bug must change a gate
// registered under docs/invariant-gates/, name an applicable registered gate, or
// declare an allowed exemption with a reason. Everything else passes untouched.
// The check only reads GitHub API metadata, including the proposed registry as
// raw text, so it never runs pull-request code, needs no secrets and works for
// fork pull requests with a read-only token.

const REGISTRY_PATH = 'docs/invariant-gates.md'
const RECORD_DIRECTORY = 'docs/invariant-gates'
const REGISTRY_START = '<!-- invariant-gates:start -->'
const REGISTRY_END = '<!-- invariant-gates:end -->'
const REGISTRY_ROW = /^\| \[`([A-Za-z0-9_]+)`\]\(\.\.\/([^)\s]+)\) \|/
const RECORD_NAME = /^([A-Za-z0-9_]+)\.md$/
const RECORD_CONTENT = /^# ([A-Za-z0-9_]+)\n\n\[Test\]\(\.\.\/\.\.\/([^)\s]+)\)\n\n## Invariant\n\n([\s\S]+?)\n\n## Owning primitive or boundary\n\n([\s\S]+)$/
const GATE_LINE = /^invariant gate:[ \t]*(.*)$/gim
const EXEMPTION_LINE = /^invariant gate exemption:[ \t]*(.*)$/gim
const EXEMPTION_REASON = /^`?([a-z][a-z-]*)`?[ \t]*(?:[—–:-][ \t]*)?(.*)$/i
const EXEMPTION_REASONS = ['one-off', 'upstream', 'non-production']
const MIN_EXPLANATION_LENGTH = 10
const DOCS = 'docs/invariant-gates.md#bug-fix-requirement'
const TEST_SOURCE_ROOTS = ['app/src/test/', 'app/src/androidTest/']
// An opening or closing HTML tag whose quoted attribute values may span lines (CommonMark raw HTML).
const HTML_TAG =
  /<\/?[A-Za-z][A-Za-z0-9-]*(?:\s+[^\s"'<>=/]+(?:\s*=\s*(?:"[^"]*"|'[^']*'|[^\s"'=<>`]+))?)*\s*\/?>/g
// A link reference definition, `[label]: destination "title"`, whose destination or title may continue on the
// next lines. A title cannot contain a blank line, matching CommonMark.
const LINK_TITLE = String.raw`(?:"(?:[^"\n]|\n(?![ \t]*\n))*"|'(?:[^'\n]|\n(?![ \t]*\n))*'|\((?:[^()\n]|\n(?![ \t]*\n))*\))`
const LINK_REFERENCE_DEFINITION = new RegExp(
  String.raw`^ {0,3}\[[^\]\n]+\]:[ \t]*\n?[ \t]*\S+(?:[ \t]*\n?[ \t]*${LINK_TITLE})?[ \t]*$`,
  'gm',
)
// Characters that render as nothing: whitespace, format characters such as zero-width spaces, and controls.
const INVISIBLE = /[\s\p{Cf}\p{Zs}\p{Cc}]/gu
const GATE_EXPLANATION_SEPARATOR = /\s+[—–-]\s+/
const FENCE_OPENING = /^ {0,3}(`{3,}|~{3,})/
// A single-line inline code span: a backtick run, then the next run of exactly the same length.
const CODE_SPAN = /(`+)(?!`)[\s\S]*?(?<!`)\1(?!`)/g

/**
 * True when [file] is a Kotlin test under a test source set (`app/src/test` or `app/src/androidTest`), with no
 * `..` segment that could step outside it. Only such files can be gates, mirroring `InvariantGateRow.kt`.
 */
function isTestSourcePath(file) {
  return TEST_SOURCE_ROOTS.some(root => file.startsWith(root)) &&
    file.endsWith('.kt') &&
    !file.split('/').includes('..')
}

/**
 * Maps each registered gate name to its repository-relative test path, read from the marked registry table.
 * Rows that point outside a test source set are dropped, so they can be neither named nor counted as gate changes.
 */
function parseRegistry(markdown) {
  const text = (markdown || '').replace(/\r\n?/g, '\n')
  const start = text.indexOf(REGISTRY_START)
  const end = text.indexOf(REGISTRY_END)
  const gates = new Map()
  if (start === -1 || end <= start) return gates
  for (const line of text.slice(start, end).split('\n')) {
    const match = REGISTRY_ROW.exec(line.trim())
    if (match && isTestSourcePath(match[2])) gates.set(match[1], match[2])
  }
  return gates
}

/** Reads the effective registry, including historical PR heads that still contain the marked table. */
function parseRegistrations(markdown, records) {
  const gates = parseRegistry(markdown)
  const registeredPaths = new Set(gates.values())
  for (const [filename, document] of records) {
    const name = RECORD_NAME.exec(filename)?.[1]
    const match = RECORD_CONTENT.exec(document.replace(/\r\n?/g, '\n').trimEnd())
    if (!name || !match || match[1] !== name || !isTestSourcePath(match[2]) ||
        !match[2].endsWith(`/${name}.kt`) || !match[3].trim() || !match[4].trim()) {
      throw new Error(`Invalid invariant gate record ${RECORD_DIRECTORY}/${filename}.`)
    }
    const file = match[2]
    if (gates.has(name) || registeredPaths.has(file)) {
      throw new Error(`Duplicate invariant gate registration for ${name} or ${file}.`)
    }
    gates.set(name, file)
    registeredPaths.add(file)
  }
  return gates
}

/**
 * Returns the description as GitHub would show it, minus text it never renders: fenced code, HTML comments
 * (including the short `<!-->` and `<!--->` forms), HTML tags with their attributes (even across lines), and link
 * reference definitions with their titles. GitHub's tag filter shows `<script>` and `<style>` content as text, so it
 * stays. Best effort, not a full renderer.
 */
function visibleProse(body) {
  return withoutCodeAndComments((body || '').replace(/\r\n?/g, '\n'))
    .replace(HTML_TAG, '')
    .replace(LINK_REFERENCE_DEFINITION, '')
}

/**
 * Drops comments and CommonMark fenced code blocks together, ignoring fences inside comments and treating comment
 * markers inside code as literal text. A fence closes only on a line of the same character, at least
 * as long as its opener, with nothing else after it — so a shorter or annotated inner fence stays hidden. An
 * unclosed fence hides everything after it. A comment that starts a line runs to its `-->`, like an HTML block. One
 * that starts mid-line is inline HTML, and stays literal text unless it closes within its paragraph, as does a
 * `<!--` inside an inline code span.
 */
function withoutCodeAndComments(text) {
  const lines = text.split('\n')
  const kept = []
  let fence = null
  let comment = false
  for (let index = 0; index < lines.length; index++) {
    const line = lines[index]
    if (fence) {
      const closing = /^ {0,3}(`{3,}|~{3,})[ \t]*$/.exec(line)
      if (closing && closing[1][0] === fence[0] && closing[1].length >= fence.length) fence = null
      continue
    }
    // Inspect a fence before comments: a comment marker in its info string is literal code too.
    const opening = !comment && FENCE_OPENING.exec(line)
    if (opening) {
      fence = opening[1]
    } else {
      let visible = ''
      let offset = 0
      while (offset < line.length) {
        if (comment) {
          const end = line.indexOf('-->', offset)
          if (end === -1) break
          comment = false
          offset = end + 3
        } else {
          const start = nextCommentOpener(line, offset)
          if (start === -1) {
            visible += line.slice(offset)
            break
          }
          const short = /^<!---?>/.exec(line.slice(start))
          const block = /^ {0,3}$/.test(line.slice(0, start))
          const literal = !short && !block && !inlineCommentCloses(lines, index, start)
          visible += line.slice(offset, literal ? start + 4 : start)
          offset = start + (short ? short[0].length : 4)
          comment = !short && !literal
        }
      }
      kept.push(visible)
    }
  }
  return kept.join('\n')
}

/** Index of the next `<!--` at or after [from] that is not inside an inline code span on [line], or -1. */
function nextCommentOpener(line, from) {
  const rest = line.slice(from)
  const spans = [...rest.matchAll(CODE_SPAN)].map(match => [match.index, match.index + match[0].length])
  let start = rest.indexOf('<!--')
  while (start !== -1) {
    const span = spans.find(([open, close]) => start >= open && start < close)
    if (!span) return from + start
    start = rest.indexOf('<!--', span[1])
  }
  return -1
}

/**
 * True when the `<!--` at [start] of `lines[index]` closes before its paragraph ends, at a blank line or a fence.
 * GitHub shows an inline comment that never closes as literal text.
 */
function inlineCommentCloses(lines, index, start) {
  if (lines[index].includes('-->', start + 4)) return true
  for (let next = index + 1; next < lines.length; next++) {
    if (!lines[next].trim() || FENCE_OPENING.test(lines[next])) return false
    if (lines[next].includes('-->')) return true
  }
  return false
}

/**
 * Collects the gate names and exemption declarations written as single visible lines in the description. A gate
 * line may end with ` — explanation`, and each name may be wrapped in backticks or a Markdown link.
 */
function parseDeclaration(body) {
  const prose = visibleProse(body)
  const gates = [...prose.matchAll(GATE_LINE)]
    .flatMap(match => match[1].split(GATE_EXPLANATION_SEPARATOR)[0].split(','))
    .map(name => name.trim().replace(/^\[([^\]]*)\]\([^)]*\)$/, '$1').replace(/^[`*]+|[`*.]+$/g, ''))
    .filter(name => name.length > 0)
  const exemptions = [...prose.matchAll(EXEMPTION_LINE)].map(match => {
    const reason = EXEMPTION_REASON.exec(match[1].trim())
    return reason
      ? { reason: reason[1].toLowerCase(), explanation: reason[2].trim() }
      : { reason: '', explanation: '' }
  })
  return { gates, exemptions }
}

/** True when a closing issue is a bug by native issue type or by the `bug` label. */
function isBugIssue(issue) {
  const labels = (issue.labels?.nodes || issue.labels || []).map(label => (label.name || label).toLowerCase())
  return issue.issueType?.name === 'Bug' || labels.includes('bug')
}

/**
 * True when an exemption explanation has at least ten visible characters once whitespace, zero-width and other
 * format or control characters are removed, and contains at least one letter or digit (not punctuation alone).
 */
function isMeaningfulExplanation(explanation) {
  const visible = explanation.replace(INVISIBLE, '')
  return [...visible].length >= MIN_EXPLANATION_LENGTH && /[\p{L}\p{N}]/u.test(visible)
}

/** Lists problems with the declared gates and exemptions; an empty list means every declaration is valid. */
function declarationErrors(declaration, registry) {
  const errors = declaration.gates
    .filter(name => !registry.has(name))
    .map(name => `"${name}" is not a gate registered in ${REGISTRY_PATH}.`)
  for (const { reason, explanation } of declaration.exemptions) {
    if (!EXEMPTION_REASONS.includes(reason)) {
      errors.push(`Exemption reason "${reason}" is not one of: ${EXEMPTION_REASONS.join(', ')}.`)
    } else if (!isMeaningfulExplanation(explanation)) {
      errors.push(`Exemption "${reason}" needs an explanation of why no reusable gate applies.`)
    }
  }
  return errors
}

/**
 * Decides the gate for one pull request. Returns `not-applicable` when no closing issue is a bug, `pass` when a
 * registered gate changed or a valid declaration exists, and `fail` for an omission or an invalid declaration.
 */
function evaluate({ closingIssues, files, body, registry }) {
  const bugs = (closingIssues || []).filter(isBugIssue).map(issue => `#${issue.number}`)
  if (bugs.length === 0) {
    return { status: 'not-applicable', message: 'No closing issue is a bug, so no invariant-gate declaration is required.' }
  }
  const declaration = parseDeclaration(body)
  const errors = declarationErrors(declaration, registry)
  if (errors.length > 0) {
    return { status: 'fail', message: `Invalid invariant-gate declaration for ${bugs.join(', ')}: ${errors.join(' ')} See ${DOCS}.` }
  }
  const registeredPaths = new Map([...registry].map(([name, file]) => [file, name]))
  const changedGates = (files || [])
    .filter(file => file.status !== 'removed' && registeredPaths.has(file.filename))
    .map(file => registeredPaths.get(file.filename))
  if (changedGates.length > 0) {
    return { status: 'pass', message: `Bug fix changes registered invariant gate(s): ${changedGates.join(', ')}.` }
  }
  if (declaration.gates.length > 0) {
    return { status: 'pass', message: `Bug fix names registered invariant gate(s): ${declaration.gates.join(', ')}.` }
  }
  if (declaration.exemptions.length > 0) {
    const reasons = declaration.exemptions.map(exemption => exemption.reason).join(', ')
    return { status: 'pass', message: `Bug fix declares an invariant-gate exemption: ${reasons}.` }
  }
  return {
    status: 'fail',
    message:
      `This pull request closes bug ${bugs.join(', ')} but neither changes a registered invariant gate, ` +
      'names one ("Invariant gate: FooCoverageTest"), nor declares an exemption ' +
      `("Invariant gate exemption: one-off|upstream|non-production — reason"). See ${DOCS}.`,
  }
}

const PULL_REQUEST_QUERY = `query($owner: String!, $repo: String!, $number: Int!, $after: String) {
  repository(owner: $owner, name: $repo) {
    pullRequest(number: $number) {
      body
      headRefOid
      closingIssuesReferences(first: 100, after: $after) {
        pageInfo { hasNextPage endCursor }
        nodes {
          number
          repository { owner { login } name }
          issueType { name }
          labels(first: 100) { pageInfo { hasNextPage } nodes { name } }
        }
      }
    }
  }
}`

/**
 * Reads the live description and every closing issue, following both pagination levels: further closing-issue
 * pages through GraphQL, and the full label list through REST for any issue with more than one page of labels.
 */
async function loadPullRequest(github, { owner, repo, number }) {
  const closingIssues = []
  let body = ''
  let headSha = ''
  let after = null
  do {
    const result = await github.graphql(PULL_REQUEST_QUERY, { owner, repo, number, after })
    const pullRequest = result.repository.pullRequest
    const references = pullRequest.closingIssuesReferences
    body = pullRequest.body
    headSha = pullRequest.headRefOid
    closingIssues.push(...references.nodes)
    after = references.pageInfo?.hasNextPage ? references.pageInfo.endCursor : null
  } while (after)
  for (const issue of closingIssues) {
    if (!issue.labels?.pageInfo?.hasNextPage || isBugIssue(issue)) continue
    const labels = await github.paginate(github.rest.issues.listLabelsOnIssue, {
      owner: issue.repository.owner.login,
      repo: issue.repository.name,
      issue_number: issue.number,
      per_page: 100,
    })
    issue.labels = { nodes: labels }
  }
  return { body, headSha, closingIssues }
}

const REGISTRY_QUERY = `query($owner: String!, $repo: String!, $legacy: String!, $records: String!) {
  repository(owner: $owner, name: $repo) {
    legacy: object(expression: $legacy) { ... on Blob { text isBinary isTruncated } }
    records: object(expression: $records) {
      ... on Tree { entries { name mode type object { ... on Blob { text isBinary isTruncated } } } }
    }
  }
}`

/** Fetches the candidate's registry as text in one request, without checking out candidate code. */
async function fetchRegistry(github, { owner, repo, headSha }) {
  const { repository } = await github.graphql(REGISTRY_QUERY, {
    owner,
    repo,
    legacy: `${headSha}:${REGISTRY_PATH}`,
    records: `${headSha}:${RECORD_DIRECTORY}`,
  })
  const { legacy, records } = repository
  const readText = (blob, file) => {
    if (blob?.isBinary !== false || blob?.isTruncated !== false || typeof blob.text !== 'string') {
      throw new Error(`Could not read the full invariant registry text at ${file}.`)
    }
    return blob.text
  }
  if (records !== null && !Array.isArray(records?.entries)) {
    throw new Error(`Could not read invariant gate records in ${RECORD_DIRECTORY}.`)
  }
  const documents = (records?.entries ?? []).map(entry => {
    if (entry.mode !== 0o100644 || entry.type !== 'blob' || !RECORD_NAME.test(entry.name)) {
      throw new Error(`Invalid invariant gate record ${RECORD_DIRECTORY}/${entry.name}.`)
    }
    return [entry.name, readText(entry.object, `${RECORD_DIRECTORY}/${entry.name}`)]
  })
  const markdown = legacy === null ? '' : readText(legacy, REGISTRY_PATH)
  return parseRegistrations(markdown, documents)
}

/**
 * Loads live pull request metadata, reads the proposed registry for closing bugs, and fails the job on a
 * gate violation. Tests may pass [registryMarkdown] to skip the registry fetch.
 */
async function run({ github, context, core, registryMarkdown }) {
  const owner = context.repo.owner
  const repo = context.repo.repo
  const number = context.payload.pull_request.number
  const { body, headSha, closingIssues } = await loadPullRequest(github, { owner, repo, number })
  const files = await github.paginate(github.rest.pulls.listFiles, { owner, repo, pull_number: number, per_page: 100 })
  let registry = new Map()
  if (closingIssues.some(isBugIssue)) {
    registry = registryMarkdown === undefined
      ? await fetchRegistry(github, { owner, repo, headSha })
      : parseRegistry(registryMarkdown)
  }
  const outcome = evaluate({ closingIssues, files, body, registry })
  if (outcome.status === 'fail') {
    core.setFailed(outcome.message)
  } else {
    core.info(outcome.message)
  }
  return outcome
}

module.exports = {
  EXEMPTION_REASONS,
  REGISTRY_PATH,
  declarationErrors,
  evaluate,
  isBugIssue,
  parseDeclaration,
  parseRegistrations,
  parseRegistry,
  run,
  visibleProse,
}
