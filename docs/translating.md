# Help translate White Noise for Android

You can start with one screen or flow. The English text is split across
[the main values files](../app/src/main/res/values/). This guide covers the app
interface. Translating messages inside a chat uses a separate language catalog.

## Pick a language and a flow

Use the Android resource qualifier for your locale. Japanese uses `values-ja`. Regional and script
variants use qualifiers such as `values-pt-rBR` and `values-b+zh+Hant`. Look for an existing locale before starting a new one.

From the repository root, run this with Python 3.10 or later:

```sh
python3 scripts/translation_worklist.py --locale ja
```

The worklist shows the priority, flow, source file, resource key, and status.
Start with the launch flows, then translate the everyday features. Most long-press
explanations can wait. An explanation that tells someone what a privacy control
exposes belongs with the control. The same applies to TalkBack labels for core actions.
The [launch priorities](translation-priorities.json) take precedence over file grouping.

## Edit the resources

For a shipped locale, edit its files under `app/src/main/res/values-<qualifier>/`.
For a new locale, put the entries you translated under
`app/src/preview/res/values-<qualifier>/`. The preview build includes that
directory. Other builds use the main resources. Use the English filenames where
practical so reviewers can find the corresponding text quickly.

- Keep the resource name, type, XML tags and format arguments. Arguments such as
  `%1$s` and `%2$d` can move to fit the sentence. Preserve Android escapes,
  deliberate line breaks and literal tokens such as `npub` and `nsec`.
- Let Android fall back for missing keys. For plurals, use the quantities your
  locale needs and always include `other`. For example, Russian uses `one`,
  `few`, and `many` for different integer counts.
- Use the screen to resolve ambiguous strings. Add an English source comment
  when future translators would need the same context. Explain the action or state. Give an example for ambiguous arguments. Leave existing `translatable="false"` entries
  in the source.
- If you use machine assistance, say which flow was machine-assisted and flag
  ambiguous wording. Have a fluent speaker review the copy before release.
  Verify what changes when someone accepts a recovery prompt or changes a privacy setting. Check destructive actions on a test profile.

| English term | Meaning to preserve |
| --- | --- |
| Sign in / sign out | Start or end access to the account on this device. Wiping device data is a separate action. |
| Private key | The secret used to control an account. Keep `nsec` and `npub` distinct. |
| Relay | A server White Noise uses to exchange events. |
| Invite | A request to join a conversation or group. |
| Leave / remove / delete | Leaving changes membership. Removing takes a chosen item or member out of its context. Deletion copy should state what is deleted and for whom. |

## Terms and style

The [glossary](translation-glossary.json) lists names that stay untranslated and
the core terms, each tied to the English keys that show it. Print how a locale
currently renders those terms:

```sh
python3 scripts/translation_worklist.py --glossary --locale fi
```

Reuse that wording in new strings. Each shipped locale also has a
[style note](translations/README.md) with its form of address, how names behave
in running text, term decisions from fluent reviewers, and open questions. The
note takes precedence over older strings that disagree with it. When a fluent
reviewer settles a term, record it in the note in the same pull request.

## Keep shipped locales current

A pull request that adds or changes English text in `app/src/main/res/values/`
updates every shipped locale in the same pull request. This applies to every
contributor, including agents.

1. Run `python3 scripts/translation_worklist.py --base "$(git merge-base origin/develop HEAD)"`.
   It lists each new or changed English key. `needs translation` names the
   locales that lack the key. For a changed key, check the translation in each
   locale listed under `in` against the new English meaning. Update it if it is
   stale and keep it if `develop` already updated it.
2. For each shipped locale, run the same command with `--locale <qualifier>`.
   Translate entries marked `missing`. Check entries marked `source changed`
   and update them only if they no longer match the English.
3. Follow the locale's style note and glossary wording.
4. In the pull request, say which strings were machine-assisted and need a fluent reviewer.

CI runs the same check against the pull request's base. A missing key fails it,
and the job summary lists changed English keys for review. A long-running branch
falls behind when `develop` adds or changes strings. After merging `develop` into
the branch, run step 1 with `--base "$(git merge-base HEAD^1 HEAD^2)"` from the
merge commit. That base is the one from before the update, so the run also
lists English that `develop` changed.

## Check and submit a pull request

Run `python3 scripts/translation_worklist.py` to check the resource files. You
can add `--base "$(git merge-base origin/develop HEAD)"` to see new or changed English keys and their
affected locales. A changed source entry calls for a review of its meaning.
Name the locale and screens in your PR. List the checks you ran and flag wording that needs a fluent reviewer.
Some screenshot tests render in other locales, including German Diagnostics and
first-run screens and right-to-left layouts. Check the baselines for the affected
screens and use `Visual changes: none` if their renders are unchanged.

For a new locale, ask for the stable PR preview. Set the preview app's language
to **System default**, then put your target language first in Android's language
settings. Reopen the affected screens and check the translated actions and errors.
Confirm unfinished screens can fall back. Restore the device language after
testing. Preview qualification follows the [CI request policy](ci-request-policy.md).

## Promote a locale

Review the launch worklist and the localized app with a fluent speaker. Try
onboarding, recovery, invites, message composition, warnings, plurals and
TalkBack. Check narrow screens and larger system text. For an RTL language,
check mirrored navigation and mixed-direction text such as links and public
keys. Android's [pseudolocales](https://developer.android.com/guide/topics/resources/pseudolocales)
are useful for layout checks before translated text is available.

Shipped locales currently require full key coverage. Promote a locale in one PR
that contains:

- the reviewed resources, moved into `app/src/main/res/values-<qualifier>/`;
- its tag in [the language picker](../app/src/main/java/dev/ipf/whitenoise/android/ui/settings/LanguageOption.kt),
  with a `language_<name>` string holding its native name in the English
  resources and in every shipped locale;
- `app_name` overlays in `app/src/debug/res/values-<qualifier>/` and
  `app/src/staging/res/values-<qualifier>/`, so those builds keep the
  *White Noise Dev* and *White Noise Staging* names;
- any intentional matches with the English string in the
  `LocalizationResourceTest` exceptions. The test discovers the locale from
  its resources;
- a [style note](translations/README.md) in `docs/translations/<qualifier>.md`;
- the language in the App language check of the
  [manual release testing guide](manual-release-testing.md) and its picker
  surface in the manual test inventory;
- updated language picker screenshot baselines.

Check the release resources and picker, System default, and persistence after
restart. Release and store listing translations are separate from the app
resource files.

## Browser translation pilot

A browser editor gives volunteers a way to contribute from the web. To pilot
[Weblate](https://docs.weblate.org/en/latest/formats/android.html), start with
one English resource file and map its matching locale XML files as a component.
Use a fork or dedicated translation branch and bring changes back through
reviewed PRs. Check XML comments, positional arguments, escaped text, plurals,
and non-translatable entries in a round-trip diff. Verify that the browser path
keeps new locales in the preview source set until promotion and that Git
contributors can still submit small PRs. Use the launch worklist to pick the
first resource group.
