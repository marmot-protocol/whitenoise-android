# Finnish (`values-fi`)

- Address the user as *sinä* (informal second person singular).
- Keep **White Noise** untranslated and inflect it without a hyphen:
  *White Noisen*, *White Noisella*, *White Noiselle*. Do not use *Kohina*.
- **Marmot** stays as the protocol name: *Marmot-protokolla*,
  *Marmot-sovellus*. The marmot emoji names use the Finnish animal word
  *murmeli*.
- A key package is an *avainpaketti*. Inbox relays are
  *saapuvien viestien releet*. A push notification is a *push-ilmoitus*,
  plural *push-ilmoitukset*.
- Archive is *Arkistoi* as an action and *Arkisto* as a file type.
- A transcript is *keskusteluhistoria* in Export and Save.
- Removing an admin names the admin rights (*ylläpitäjän oikeudet*), not the person.
- Debug and staging builds keep the names *White Noise Dev* and
  *White Noise Staging*.

Reviews: a native Finnish speaker translated the locale, and a second native
speaker read it through. Their corrections are in pull request #3845. The
strings `develop` added before the merge (People you follow, linked chat sync,
wipe when unlinked, `agent_session_title_as_group_name`, and the group-change
sync warnings and `group_change_question_more_people`) were machine-assisted
and still need a native read.
