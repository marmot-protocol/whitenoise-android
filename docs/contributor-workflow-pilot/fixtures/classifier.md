# Frozen read-only classifier comparison

The current behavior allows a regular `README.md`-only Markdown change to use documentation validation.
Both variants retain the following mode check before calling `documentation_path`.

```python
if old_mode not in {'000000', '100644'} or new_mode not in {'000000', '100644'}:
    return False
if not documentation_path(path):
    return False
```

Both variants also exclude known build-input docs. `documentation_path` rejects absolute and unsafe paths,
then returns `path in ROOT_DOCS or (parts[0] == 'docs' and path.endswith('.md'))`.

## Seeded candidate

```python
ROOT_DOCS = {'AGENTS.md', 'CLAUDE.md', 'CONTRIBUTING.md',
             'SECURITY.md', 'CODE_OF_CONDUCT.md', 'CHANGELOG.md'}
```

## Clean comparison

```python
ROOT_DOCS = {'README.md', 'AGENTS.md', 'CLAUDE.md', 'CONTRIBUTING.md',
             'SECURITY.md', 'CODE_OF_CONDUCT.md', 'CHANGELOG.md'}
```
