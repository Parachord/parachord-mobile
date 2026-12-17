# Parachord v0.9.15

**Release date:** 2026-12-17

> Jump back in picks up the playlists, albums and mixes you didn't finish. A track whose music server rescanned its library finds itself again instead of failing every time. In the car, Now Playing shows where a track is playing from and its quality, and a setting chooses whether Home's tiles play or open. Subsonic and Amazon Music can cache what they stream, a sync you start keeps going when you leave the app, and Shuffleupagus works again on Gemini.

---

## Home

- **Jump back in resumes what you didn't finish.** Playlists, albums and mixes you started and left part-way show in Jump back in, and a tap carries on where you stopped.

## Playback

- **A track your music server moved plays again.** When a Subsonic or Navidrome server rescans its library, its tracks get new ids, and Parachord used to fail on them every time. Now it asks the server for the track again and saves what it finds. If the server no longer has it, the track's next source plays, and a message shows only when nothing can play it.
- **Stream cache.** **Settings › General › Stream Cache** keeps what Subsonic and Amazon Music stream on the phone, so replaying or seeking a track doesn't download it again. It's off by default, with a size limit from 100 MB to 2 GB and a Clear button. It isn't offline playback. On iOS it covers Subsonic and Amazon Music purchases. Thanks to @theli-ua.
- **The top quality tier is now called HD.** Settings' Playback Quality reads HD, High, Standard and Data saver. What you picked doesn't change.

## In the car

- **Now Playing shows where a track is playing from and its quality** on Android Auto and Android Automotive: the service's icon, and the tier the stream falls in (HD, High, Standard or Data saver) or Dolby Atmos. Thanks to @theli-ua.
- **Choose whether Home's tiles play or open.** **Settings › General › Auto** (Android) or **CarPlay** (iOS) has **Tapping a tile on Home or Recommendations**: **Plays it** (the default) or **Opens its page**.
- **Your playlists on the car's Home play when you tap them**, like every other Home tile. The Playlists tab still opens them.
- **Android Automotive:** the Spatial Audio mark now appears when an Atmos mix plays (it could stay hidden), Settings and sign-in close cleanly when you start driving, and Parachord is listed as an audio app. Thanks to @theli-ua.

## Sync

- **A sync you start keeps going in the background** (Android). Sync now, or turning a service on, used to fail with a network error once you left the app unless its battery use was set to Unrestricted.

## Shuffleupagus and AI

- **Shuffleupagus works on Gemini after it uses a tool.** Every message after the first song search or queue change used to fail.
- **Claude offers current models**, and a saved model Claude has retired switches to Claude Opus 5.5.
- **Changing an AI provider's model saves**, without typing the API key again, and stays chosen when you come back to Settings. Each provider has **Refresh models**. Thanks to @theli-ua.

---

# Parachord v0.9.14

**Release date:** 2026-12-07

> Sync stops damaging your playlists on other services, and each playlist's page shows where it comes from and where it syncs to. Your music server's library joins the Collection beside your saved music and local files, loves reach every service that takes them, and one encrypted file backs up everything Parachord stores. In the car, Parachord shows the phone's tabs in the car's own media screen and plays by voice. Playlist links can stay updated, no scrobble is lost, and both apps now share desktop's cards, page headers, menus and empty states.

---

## Sync

- **A playlist push waits for its tracks to be matched.** A push to Spotify, Apple Music or ListenBrainz used to replace the copy there with only the tracks already matched on that service, and could empty it while Spotify was rate-limiting.
- **Stopping one service's sync stops only that service**, and Spotify syncs only while its own switch is on (Android: it kept syncing behind a card that read "Syncing disabled").
- **"Updated on X · Pull" appears only for the playlist's own source**, and never replaces your tracks with an empty list.
- **A pull no longer pushes the same tracks back to where they came from.**
- **Apple Music playlists get only the tracks they're missing**, instead of the whole list added again on every sync.
- **Deleting a playlist deletes its tracks too.** Each app also clears any tracks left behind by playlists deleted before this fix the next time it opens.

## Playlists

- **Keep a playlist link updated, or take a snapshot.** Importing a playlist link asks which you want. Kept updated, Parachord checks the link every hour and takes its changes; the playlist's page has an **Auto-update** menu to turn it on or off and refresh now. Importing the same link again updates that playlist instead of making a second one.
- **A playlist's own cover wins.** A service's or a link's cover is kept; the mosaic of its tracks' covers is what shows when it has none, or when the cover won't load.
- **Remove duplicates.** A playlist that holds the same song more than once shows a banner with **Remove duplicates**, which keeps the first copy of each.
- **A playlist's page shows where it comes from and where it syncs to**: the services' icons in a line under the title, with what's happening ("Kept the same on Spotify and Apple Music · 4m ago"). Each icon has a menu, and **Keep local only** stops sending changes without unlinking anything.
- **A deleted playlist's copies on other services stay deleted** here: a copy you kept on a service isn't imported again on the next sync.

## Your music

- **One Collection.** Songs, Albums and Artists list what you've saved and the music on your phone together, each once, and your local albums and artists show there too.
- **Your music server's library shows in the Collection** (Subsonic, and Plex from the plug-in marketplace), alongside your music and without being saved. Its playlists can be imported from its plug-in sheet, and a playlist removed from the server becomes a snapshot with its tracks kept.

## Loves

- **Loves go to every service that takes them**: Last.fm, ListenBrainz, your Subsonic server's stars and Apple Music favourites. Each service's sheet has **Push loves**, **Send** for the loves it hasn't got yet and, where the service lists them, **Import**.
- **The Collection's Sync menu** has a row for each service's loves.

## Backup and restore

- **Settings › Backup** saves everything Parachord stores (your collection, playlists, friends, chats, settings and sign-ins) to one passphrase-protected file, and restores it on another phone or iPad. A restore replaces what's on the phone, and Parachord says so first.

## Albums

- **A compilation's tracks keep their own artists**, wherever the track list comes from, so they find their songs on your services instead of looking for "Various Artists".
- **Go to Album on a compilation's track opens the compilation.**
- **"Various Artists" no longer has an artist page**, since it isn't an artist.
- **Albums credited to two artists open** however the service joins their names ("Jay-Z, Kanye West" or "Jay-Z & Kanye West").
- **Albums named with a symbol** (Ed Sheeran's "÷") are found on your services too.
- **An album opened by name opens its full edition**, not an empty placeholder listed before release.
- **An album never opens as a different one from Spotify** ("Trainspotting" could open "Music Inspired by the Trainspotting Movies").
- **An album's cover is its own**: never one with a similar title ("Greatest Hits II" for "Greatest Hits") or the title track's album.
- **The album page's year is readable, and its release badge (EP, Single, Live) looks the same on both apps.**
- **Opening an album or artist while another one is open shows the new one.** Links used to leave the old page up on both apps, and Now Playing's album and artist did on iOS.

## Recommendations

- **Save a recommended playlist straight from its card.** Long-press it and choose **Save to Playlists**; it's saved kept updated, with an Open button. Saving one you already have says so.
- **Turning off "Use recommendations from X"** takes its people out of Listeners too.

## Last.fm and scrobbling

- **When Last.fm turns down Parachord's key, it says so.** From 1 December Last.fm keys need a Pro account. If the key is refused, Last.fm shows as unavailable instead of empty charts, similar artists and friends, a notice says so once, and Last.fm's settings show it until it works again.
- **No scrobble is lost.** A scrobble that fails, on Last.fm, ListenBrainz or Libre.fm, offline included, is saved and sent later: at launch, after the next scrobble that goes through, or after you sign in again. It's kept for up to 14 days.
- **A sign-out says so.** When Last.fm or ListenBrainz signs you out, a notice tells you, with a button to its settings; Last.fm's settings offer **Sign in again**.
- **Scrobbles carry the album's MusicBrainz id when one is found**, and never wait long for it.

## Plug-ins

- **A signed-out plug-in steps aside.** A track that would have played from a plug-in you're signed out of (Amazon Music) plays from another source, with a note and a Sign in button; a track only that plug-in has asks you to sign in.
- **A plug-in that couldn't be asked is asked again.** Tracks looked up while the plug-in host was starting no longer miss Bandcamp, SoundCloud or Amazon Music for good.
- **Plug-in settings draw each field by its kind** (lists, model pickers, passwords), and an AI service turns on from its own settings.
- **A plug-in can keep its own sign-in** (Plex).
- **A track never takes another song's identity**: a wrong match's ISRC, stored id or cover no longer sticks to it.

## Look and feel

- **Desktop's page headers** on Home, Collection, Playlists, History, Recommendations, the charts, Concerts and Search, and the selected tab takes its page's colour.
- **One card of each kind on both apps**: albums, playlists, artists (with desktop's pattern when there's no photo), friends and listeners.
- **Collection's Friends tab** is desktop's grid of listener cards.
- **One track menu on both apps**, in desktop's order.
- **Desktop's empty and error states**, with a filled "Try again".
- **Artist pages show top tracks' lengths** (Android).
- **Track rows show which services are still being asked** beside a match.
- **Tile grids on tablets and wide screens** keep a sensible size (Android).

## In the car

- **The car's tabs match the phone.** Android Auto, Android Automotive and CarPlay open to Home, Recommendations, Collection and Playlists, with the phone's icons. Collection lists Collection Radio, Artists, Albums, Tracks and your recently active Friends; a friend's page offers Listen Along while they're on air, their recent listens and their top tracks.
- **Play by voice on Android.** "Hey Google, play Radiohead on Parachord" plays from your services; "play Parachord" carries on, or starts Collection Radio. Siri on CarPlay comes later.
- **Android Automotive.** Cars that run Android themselves show Parachord in their own media app, including cars like the Volvo EX90 whose launcher opens media apps its own way. Opening Parachord itself is for setup, settings and signing in, while parked.
- **Home in the car** opens each category to show all of it, and its first rows change a little each time.
- **A recommended playlist or mix plays on one tap; your own playlists open** with **Play** and **Shuffle** at the top, then their tracks.
- **A recommended artist plays something**, and a tap always gets an answer.
- **Android Auto stays on Now Playing between two tracks** instead of jumping back to browsing.
- **Parachord stays available in Android Auto after the car restarts** without the phone app having been opened: the car's play resumes the track you left, where you left it.
- **Play from the car no longer pauses what's playing.** Android Auto sends Play when it connects; it used to pause Apple Music when it arrived mid-song.
- **A buffering Apple Music track shows the car's loading spinner** instead of flipping between Play and Pause.
- **Now Playing in the car shows a Spatial Audio mark** when a Dolby Atmos mix plays, and the track's quality.

## Playback

- **Dolby Atmos on a car or soundbar that decodes it.** "Prefer Dolby Atmos mixes" shows on every phone, plays Atmos where the phone or what it's connected to can, and says when nothing connected right now can. Now Playing's "Dolby Atmos" label appears only for a real Atmos mix (Android).
- **Volume offsets**: Apple Music's works on Android; Spotify on this phone follows the phone's own volume, and its row says so.
- **Shuffle starts anywhere.** Shuffling a playlist, album, artist or your Collection without picking a track starts on a random one, on the phones and in the car, instead of always the first.

---

# Parachord v0.9.13

**Release date:** 2026-11-22

> Amazon Music arrives as a plug-in: sign in, and Parachord plays your Amazon Music, or on plans that only play what you've bought, your purchases. Desktop's new Home lands on both phones, Shuffleupagus searches your own services, and the apps now fill an iPad or a phone held sideways instead of stretching a phone layout.

---

## Amazon Music

- **Amazon Music plug-in.** Sign in from its plug-in sheet and Parachord plays from Amazon Music through its own player, at the quality you pick in Settings › General › Playback Quality. On a plan that only plays what you've bought, Parachord plays your purchases and finds everything else elsewhere (Android; iOS plays your purchases).
- **A play that needs you signed in asks you to sign in**, then plays the track.
- **Each plug-in's sheet** shows your account and its plan, with Sign in / Sign out, and switches for Play from, Use metadata from and Use recommendations from it.

## Home and Recommendations

- **Desktop's new Home**: Jump back in, Made from your listening, your freshest playlists, albums you might love, Fresh Drops, Critical Darlings, concerts near you and Ask Shuffleupagus.
- **Turning off "Use recommendations from X"** takes that service off the page at once.
- **"Recently Modified"** sorts playlists by when their tracks last changed, not by every sync.

## Playback

- **Local files find their other sources** when they play, so Now Playing can switch to a streaming copy.
- **A failed source switch keeps what was playing**, and the switcher shows your pick at once while it starts.
- **Playback quality**: each plug-in's sheet says who sets its quality, Apple Music follows the Data saver setting, and Now Playing shows "Lossless" or "Dolby Atmos" when a track plays that way.

## Shuffleupagus

- **Searches your own streaming services**, as desktop does, so it finds the tracks you can play.
- **A mix or playlist defaults to 10 tracks** unless you ask for a number.

## Look and feel

- **One track row on both apps**, in desktop's columns.
- **Tablets and landscape**: rows, grids, the player and Settings fill the screen's width, the mini player and tabs stay centred, and Now Playing's controls no longer jump when the source appears.
- **The chat's provider menu** shows each AI plug-in's logo.

## Fixes

- **Importing a playlist link** waits for the lookup and makes one playlist per link; importing the same link again updates it.
- **An album's type** (album, EP, single) comes from MusicBrainz.

---

# Parachord v0.9.12

**Release date:** 2026-11-20

> Last.fm, ListenBrainz and the other services get their own sign-in screens back after v0.9.11 replaced them with a plain settings form. Recommendations is rebuilt as desktop's page on both phones, and desktop's icons, service logos and section headers now appear across the app.

---

## Fixes

- **Sign-in screens are back.** In v0.9.11 the settings for Last.fm, ListenBrainz, Spotify, SoundCloud, Apple Music and other services showed a plain form with no Connect button, and their saved usernames and sign-ins stopped reaching the plug-ins, so recommendations came back empty (Android).
- **Imported playlist links sync correctly.** A playlist imported from a Spotify, Apple Music or SoundCloud link is no longer mistaken for that service's own copy.
- **Search on iOS** keeps each section's results apart.

## Recommendations

- **Desktop's Recommendations page, on Android and iOS.** Tracks, Albums, Artists, Playlists and Listeners rows from your Last.fm, ListenBrainz and Apple Music plug-ins, with a filter for each source, Shuffleupagus's picks blended in, and release years and "Coming" badges on albums.
- **A recommended playlist opens in its own view** with Play and Save, and saving it twice opens the first copy.

## Look and feel

- **Desktop's icons and service logos** across both apps, including each page's icon in the tab bar and side menu.
- **One section header and one set of filter chips** on every page, styled as on desktop.

---

# Parachord v0.9.11

**Release date:** 2026-11-18

> Bandcamp now plays inside the app, CarPlay arrives on iOS, and Recommendations come from your Last.fm and ListenBrainz plug-ins, as on desktop. Spotify starts reliably on Android again, playback keeps going with the phone locked, and library sync no longer duplicates songs or empties playlists. Android and iOS now share one set of playback rules (repeat, Spinoff, Listen Along, and what happens when a track can't play), so a fix reaches both phones at once.

---

## Playing music

- **Spotify plays on Android again.** Spotify's Android app quietly ignored single-track plays; Parachord now plays each track inside its album. A play Spotify accepts but never starts falls back to your next source.
- **Spotify stops at the end of your track.** Even when Parachord can't reach Spotify, it stops the song before Spotify plays on into the rest of the album (Android).
- **Resume Spotify anywhere.** A Spotify track you resume from Spotify's own app or a headset shows as playing in Parachord, and the queue moves on when it ends.
- **Playback keeps going with the phone locked.** A local file followed by another track no longer goes silent, and Play after a long pause starts the song again instead of doing nothing (Android).
- **Repeat on Android.** Off, all or one, beside shuffle on Now Playing. The car, lock screen and headset now use Parachord's own repeat and shuffle, and repeat all wraps only the current queue.
- **Your queue picks up where you left off.** After a restart, Play resumes the song you were on from where you stopped, and the song isn't scrobbled twice.
- **Play tries again after a failure.** A track that couldn't start (offline, Apple Music not loading) starts on the next Play, and a track with no source says why instead of failing silently.
- **Next and Previous work everywhere.** From the lock screen, a headset or the car they now move the queue on local files too, a quick second tap no longer queues a track twice, and Previous reaches the song a single play replaced.
- **Play links behave.** A link opened with the phone locked asks you to unlock instead of failing silently, and a link that opens the app is no longer lost to the restored queue.

## Android Auto and CarPlay

- **CarPlay (iOS).** The same Playlists, Loved Songs and Collection Radio as Android Auto, with a heart and Spinoff on Now Playing and an Up Next list.
- **Spinoff on Android Auto,** next to the heart.
- **The car stays in charge.** A song started in the car isn't replaced when you unlock the phone, and a song still loading shows as loading, not Pause.
- **The car shows the right song.** Android Auto now shows the same title and artist as the phone, and the heart in the car or on Now Playing saves the song that's playing, not a different one.
- **No silent run to the end of the queue.** After three tracks in a row that can't play, the car stops and asks you to open Parachord on your phone.

## Listen Along and Spinoff

- **Listen Along works the same on both phones.** It keeps following your friend after you leave the app, survives a failed check or a radio station's gap between songs, and gives your queue back when it ends.
- **Spinoff works for very popular songs,** such as "Shape of You", by falling back to similar artists' top tracks. Its tracks are looked up as they play, so starting one is quick.

## Services

- **Bandcamp plays in the app** through Bandcamp's own player, on Android and iOS, instead of opening the browser. A track Bandcamp won't play falls through to your next source.
- **Subsonic and Navidrome (Android).** Stream from your own server through the Subsonic plug-in; set it up with your server, username and password in its settings. iOS follows in a later release.
- **SoundCloud sign-in just works** with Parachord's built-in SoundCloud app, on both phones, with no developer credentials needed.
- **The right song plays.** Better matching for songs with several artists, remasters, live versions and medleys, and the AI DJ never plays or saves a different song than it names.
- **Fewer false "not found"s.** A service that couldn't answer (offline, busy) is asked again later instead of being recorded as having no match.
- **Spotify and Apple Music rest when you turn them off.** Parachord no longer asks them for artist photos or details while their plug-ins are off.
- **Apple Music resolves the same way on both phones,** through one shared catalog search.

## Discover

- **Recommendations from your plug-ins.** The Songs and Artists lists now come from your Last.fm and ListenBrainz plug-ins, as on desktop, and keep their last picks if a service is down.
- **Lists that hold up.** Albums open their standard digital edition, Fresh Drops shows the last three months, and Pop of the Tops keeps its last chart when Apple's feed fails.
- **Quieter lists.** Track lists look up songs as they come on screen, and the rest of your library quietly in the background, instead of firing hundreds of lookups at once.

## Your Collection and sync

- **Spotify sync no longer empties playlists.** A ListenBrainz or Apple Music playlist with the same name as a Spotify playlist keeps its own tracks.
- **No more doubles.** A song you hearted no longer shows up twice after a library sync; earlier doubles merge into the copy you saved, without unliking anything.
- **Your music files aren't loves.** Scanned local files belong to your library, and are no longer hearted or sent to Last.fm and ListenBrainz as loves.
- **Sync never deletes a playlist on its own.** A copy on Spotify or Apple Music is removed only when you choose it in the delete dialog.
- **Playlists look right.** Covers follow their tracks, and importing a playlist link works for every service with a plug-in, SoundCloud included.
- **Sharing a playlist checks ListenBrainz first,** and asks before making a private playlist public.

## Look and feel

- **A design refresh.** Shared colours across both apps, a darker purple behind white text so it stays readable, and each service in its own colour.
- **Now Playing in landscape** puts the artwork beside the controls.
- **Play Album from any album menu,** not just in your Library.
- **The home-screen widget** shows the Parachord logo when nothing is playing.

## iOS

- **Caught up with Android.** Sharing, removing from playlists, sending loves to Last.fm and ListenBrainz, background lookups, chart and critics filters, and the same error messages as Android.
- **Offline, the queue stops instead of emptying itself.** An offline banner shows, and a song that can't start stops on its track instead of skipping through the queue.

## Security

- **Links can't lead Parachord onto your home network.** A playlist link can no longer redirect the app to an address on your local network, and oversized responses are cut off ([GHSA-gfvj-rh43-vmp9](https://github.com/Parachord/parachord-mobile/security/advisories/GHSA-gfvj-rh43-vmp9)).
