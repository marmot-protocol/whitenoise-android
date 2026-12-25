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
- *Ladata* means loading or downloading. A failed upload is *ei voitu lähettää*,
  or *ei voitu lähettää palvelimelle* where the text also says that a message or
  an invitation was not sent.
- A transcript is *keskusteluhistoria* in Export and Save.
- Removing an admin names the admin rights (*ylläpitäjän oikeudet*), not the person.
- Debug and staging builds keep the names *White Noise Dev* and
  *White Noise Staging*.

Reviews: a native Finnish speaker translated the locale, and a second native
speaker read it through on 19 November 2026. Their corrections are in pull
request #3845. Every string added after that read was drafted without a native
check and still needs one. In that pull request these are commits fb769fefe3
(410 strings), 045706d08e (111), 77645ee79a (46) and ff9586c4 (169, plus 20
rewritten), and the final sync: People you follow, linked chat sync, wipe when
unlinked, `agent_session_title_as_group_name`, the group-change sync warnings
and `group_change_question_more_people`.

The composer agent button and its menu (`agent_composer_shortcut`,
`explanation_composer_agent` and the `agent_selector_*` strings) were also
drafted without a native check.
