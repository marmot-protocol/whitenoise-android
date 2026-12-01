# Locale style notes

Each shipped locale has a note here named after its resource qualifier, such as
`fi.md` for `values-fi`. `scripts/translation_worklist.py` fails when a shipped
locale has no note.

A note records what the strings alone do not show:

- how the app addresses the user;
- how names from the [glossary](../translation-glossary.json) behave in running text;
- term decisions made by fluent reviewers, with the reason when it matters;
- open inconsistencies that need a fluent reviewer;
- who reviewed the locale, and in which pull request.

Print the locale's current wording for the glossary terms with
`python3 scripts/translation_worklist.py --glossary --locale <qualifier>`.
That output comes from the resources, so it stays current. Write a decision
here only when a translator should not copy the existing wording, or when the
existing wording needs a reason.
