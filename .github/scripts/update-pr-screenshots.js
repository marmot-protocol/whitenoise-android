const START = '<!-- pr-screenshots:start -->'
const END = '<!-- pr-screenshots:end -->'
const SNAPSHOT_PREFIX = 'app/src/test/snapshots/'
const MAX_INLINE_SNAPSHOTS = 4
const MAX_BASELINE_NAMES_LENGTH = 24_000
// Opt-out for purely behavioral changes to UI sources, where nothing renders
// differently and a screenshot baseline would be noise. The declaration is
// deliberate prose in the PR description, so reviewers see and can challenge it.
const NO_VISUAL_CHANGES_MARKER = /^visual changes:[ \t]*none\b/im

function escapeCell(value) {
  return value.replaceAll('|', '\\|')
}

function repoFileUrl(repository, sha, path) {
  const encodedPath = path.split('/').map(encodeURIComponent).join('/')
  return `https://github.com/${repository}/blob/${sha}/${encodedPath}?raw=1`
}

function isUiFile(path) {
  return (path.startsWith('app/src/main/java/') && path.includes('/ui/') && path.endsWith('.kt')) ||
    path.startsWith('app/src/main/res/') ||
    (path.startsWith('app/src/test/java/') && path.includes('/ui/screenshot/')) ||
    path.startsWith(SNAPSHOT_PREFIX)
}

function isMissingVisualCoverage(files) {
  const hasUiChanges = files.some(file => isUiFile(file.filename))
  const hasSnapshotChanges = files.some(file =>
    file.filename.startsWith(SNAPSHOT_PREFIX) &&
    file.filename.endsWith('.png') &&
    file.status !== 'removed')
  return hasUiChanges && !hasSnapshotChanges
}

function declaresNoVisualChanges(body) {
  // The declaration must be visible prose: drop fenced code and HTML comments
  // first so hidden text cannot disable enforcement, and require the marker to
  // sit on one line.
  const visible = (body || '')
    .replace(/(```|~~~)[\s\S]*?(?:\1|$)/g, '')
    .replace(/<!--[\s\S]*?(?:-->|$)/g, '')
  return NO_VISUAL_CHANGES_MARKER.test(visible)
}

function renderSection(pr, files) {
  const snapshots = files
    .filter(file => file.filename.startsWith(SNAPSHOT_PREFIX) && file.filename.endsWith('.png'))
    .sort((a, b) => a.filename.localeCompare(b.filename))
  const uiFiles = files.filter(file => isUiFile(file.filename))
  const lines = [START, '## Visual changes', '']

  if (snapshots.length === 0) {
    if (uiFiles.length === 0) {
      lines.push('No UI-affecting files were detected in this pull request.')
    } else if (declaresNoVisualChanges(pr.body)) {
      lines.push('UI-affecting files changed, and the description declares "Visual changes: none" — the author states nothing renders differently.')
    } else {
      lines.push('⚠️ UI-affecting files changed, but no committed Roborazzi screenshots changed. Please add or update a screenshot test when the change is visual.')
    }
  } else {
    lines.push(
      `Generated from the committed Roborazzi baselines at head \`${pr.head.sha}\`. This section updates automatically when new commits are pushed.`,
      '',
    )
    if (snapshots.length > MAX_INLINE_SNAPSHOTS) {
      const gallery = `https://github.com/${pr.head.repo.full_name}/tree/${pr.head.sha}/${SNAPSHOT_PREFIX.slice(0, -1)}`
      const names = snapshots.map(file => `- ${escapeCell(file.filename.slice(SNAPSHOT_PREFIX.length))} (${file.status})`).join('\n')
      lines.push(
        `Showing ${MAX_INLINE_SNAPSHOTS} of ${snapshots.length} changed baselines below. [Browse all current baselines](${gallery}); the pull request's Files changed tab contains every comparison.`,
        '',
        '<details>', '<summary>All changed baseline names</summary>', '',
        names.length <= MAX_BASELINE_NAMES_LENGTH ? names : 'The complete list exceeds the description budget; see the Files changed tab for every baseline.',
        '', '</details>', '',
      )
    }
    for (const file of snapshots.slice(0, MAX_INLINE_SNAPSHOTS)) {
      const title = escapeCell(file.filename.slice(SNAPSHOT_PREFIX.length))
      const before = repoFileUrl(pr.base.repo.full_name, pr.base.sha, file.previous_filename || file.filename)
      const after = repoFileUrl(pr.head.repo.full_name, pr.head.sha, file.filename)

      lines.push(`### ${title}`, '')
      if (file.status === 'added') {
        lines.push('| Current |', '| --- |', `| ![${title}](${after}) |`)
      } else if (file.status === 'removed') {
        lines.push('| Removed baseline |', '| --- |', `| ![${title}](${before}) |`)
      } else {
        lines.push('| Before | After |', '| --- | --- |', `| ![Before: ${title}](${before}) | ![After: ${title}](${after}) |`)
      }
      lines.push('')
    }
  }

  lines.push(END)
  return lines.join('\n')
}

function replaceSection(body, section) {
  const current = body || ''
  const start = current.indexOf(START)
  const end = current.indexOf(END)
  if (start !== -1 && end > start) {
    return `${current.slice(0, start)}${section}${current.slice(end + END.length)}`
  }
  return `${current}${current.length ? '\n\n' : ''}${section}`
}

// pulls.listFiles stops at 3,000 paths. A release can reach that limit
// before the first snapshot. Compare immutable tree metadata without
// checking out or executing anything from the PR in pull_request_target.
async function visualFiles(github, repo, pr) {
  if ((pr.changed_files ?? 0) < 3000) {
    return github.paginate(github.rest.pulls.listFiles, {
      ...repo,
      pull_number: pr.number,
      per_page: 100,
    })
  }

  const { data: comparison } = await github.rest.repos.compareCommitsWithBasehead({
    ...repo,
    basehead: `${pr.base.sha}...${pr.head.sha}`,
    per_page: 1,
  })
  const { data: head } = await github.rest.git.getCommit({ ...repo, commit_sha: pr.head.sha })

  async function index(treeSha) {
    const { data } = await github.rest.git.getTree({ ...repo, tree_sha: treeSha, recursive: '1' })
    if (data.truncated) throw new Error('GitHub truncated the tree used to check screenshot coverage')
    return new Map(data.tree
      .filter(entry => entry.type === 'blob' && isUiFile(entry.path))
      .map(entry => [entry.path, entry.sha]))
  }

  const before = await index(comparison.merge_base_commit.commit.tree.sha)
  const after = await index(head.tree.sha)
  const files = []
  for (const [filename, sha] of after) {
    if (before.get(filename) !== sha) {
      files.push({ filename, status: before.has(filename) ? 'modified' : 'added' })
    }
  }
  for (const filename of before.keys()) {
    if (!after.has(filename)) files.push({ filename, status: 'removed' })
  }
  return files
}

async function run({ github, context, core }) {
  const { data: pr } = await github.rest.pulls.get({
    owner: context.repo.owner,
    repo: context.repo.repo,
    pull_number: context.payload.pull_request.number,
  })
  const files = await visualFiles(github, context.repo, pr)
  const section = renderSection(pr, files)

  try {
    await github.rest.pulls.update({
      owner: context.repo.owner,
      repo: context.repo.repo,
      pull_number: pr.number,
      body: replaceSection(pr.body, section),
    })
    core.info('Updated the pull request description with the visual changes section.')
  } catch (error) {
    core.warning(`Could not edit the pull request description; using a comment instead: ${error.message}`)
    const comments = await github.paginate(github.rest.issues.listComments, {
      owner: context.repo.owner,
      repo: context.repo.repo,
      issue_number: pr.number,
      per_page: 100,
    })
    const existing = comments.find(comment => comment.user.type === 'Bot' && comment.body?.includes(START))
    const request = {
      owner: context.repo.owner,
      repo: context.repo.repo,
      issue_number: pr.number,
      body: section,
    }
    if (existing) {
      await github.rest.issues.updateComment({ ...request, comment_id: existing.id })
    } else {
      await github.rest.issues.createComment(request)
    }
  }

  if (isMissingVisualCoverage(files)) {
    if (declaresNoVisualChanges(pr.body)) {
      core.info('UI-affecting files changed, and the description declares "Visual changes: none" — accepting the behavioral opt-out.')
    } else {
      core.setFailed(
        'UI-affecting files changed without a committed Roborazzi screenshot baseline. ' +
        'Add or update a screenshot test and commit its generated PNG, ' +
        'or declare "Visual changes: none" in the description when nothing renders differently.',
      )
    }
  }
}

module.exports = { isUiFile, isMissingVisualCoverage, declaresNoVisualChanges, renderSection, replaceSection, repoFileUrl, run }
