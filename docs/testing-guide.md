# Testing Recall

Recall lets you study [Anki](https://apps.ankiweb.net/) flashcards on the Light Phone III. This guide goes from nothing installed to studying a small test deck on the phone, in about 15 minutes.

You need:

- a Light Phone III with Recall 0.1.4 or later
- a Mac, Windows or Linux computer
- both on the same Wi-Fi network

**Why there's a server to set up:** Anki apps normally sync through Anki's own service, AnkiWeb. A new app needs permission from the Anki team to use it, which we've requested and are waiting on. Until then, Recall syncs with a copy of Anki's official sync server running on your computer. You only set it up once.

**Prefer to watch?** The ["Setting up sync" video](https://github.com/ChopinDavid/recall-lightos#setting-up-sync) in the README shows the setup on a Mac, using option A below.

## 1. Install Anki and make a few cards

1. Install the Anki desktop app from [apps.ankiweb.net](https://apps.ankiweb.net/) and open it.
2. **Already use Anki?** Choose **File → Switch Profile → Add** and open the new profile, so the test stays away from your own cards and AnkiWeb account.
3. Click **Create Deck** and name it `Recall test`.
4. Click **Add**, and add these five cards to that deck. The note type is chosen at the top left of the Add window.

| Note type | What to enter | What it tests |
|---|---|---|
| Basic | Front: `What is the capital of France?` Back: `Paris` | A plain card |
| Basic | Front: `What does this sound like?` plus a short recording (the microphone button). Back: `Me` | Audio |
| Basic | Front: `What is this?` plus any picture, pasted in. Back: what it is | Images |
| Basic (type in the answer) | Front: `Type the capital of Germany` Back: `Berlin` | Typing an answer |
| Cloze | Text: `{{c1::Rome}} is the capital of {{c2::Italy}}` | Fill in the blank (this makes two cards) |

To test with more cards, download any [shared deck](https://ankiweb.net/shared/decks) and open the file to import it.

## 2. Start the sync server

Pick one. Both run Anki's own server.

### Option A: one-line setup (starts by itself from then on)

Follow the command for your computer on the [recall-server page](https://github.com/ChopinDavid/recall-server). On a Mac or Linux, paste this into the Terminal app:

```sh
curl -fsSL https://raw.githubusercontent.com/ChopinDavid/recall-server/main/setup-server.sh | sh
```

It asks for a username and password, then prints them with the **address** to enter on the phone. Keep that window open for step 4.

### Option B: the server built into Anki (nothing extra to install)

On a Mac, paste this into the Terminal app, with a username and password of your own in place of `tester:choose-a-password`:

```sh
SYNC_USER1=tester:choose-a-password /Applications/Anki.app/Contents/MacOS/anki --syncserver
```

For Windows and Linux, see [Anki's manual](https://docs.ankiweb.net/manual/sync-server#from-a-packaged-build). The server runs until you close that window.

The address for the phone is `http://`, then your computer's IP address, then `:8080/`. For example: `http://192.168.1.20:8080/`. To find the IP address:

- **Mac:** hold Option and click the Wi-Fi icon in the menu bar
- **Windows:** run `ipconfig` and look for "IPv4 Address"
- **Linux:** run `hostname -I`

## 3. Send your cards to the server

In the Anki desktop app:

1. Open **Preferences → Syncing** (in the **Anki** menu on a Mac, or **Tools** on Windows and Linux). Under **Self-hosted sync server**, enter `http://localhost:8080/`.
2. Close Anki and open it again.
3. Click **Sync** and log in with the username and password from step 2. The box labeled **Email** takes the username.
4. Anki finds the server empty and asks "AnkiWeb collection has no cards. Replace it with local collection?" Say yes. If it asks which side to keep instead, choose **Upload to AnkiWeb**.

Anki calls the server "AnkiWeb" in its messages even when it's using yours.

## 4. Connect the phone

1. Open Recall. Fill in:
   - **Sync endpoint:** the address from step 2, including `http://` and the `/` at the end
   - **Username** and **Password:** the ones from step 2

   To save each one, tap the **triangle** at the bottom of the keyboard. The number and symbol page doesn't have it, so after typing the address, tap **ABC** to get it back.
2. Tap **download collection**.

Your `Recall test` deck appears, with the number of cards waiting.

Testing on the LightOS emulator, on the same computer as the server? The endpoint is `http://10.0.2.2:8080/`.

## 5. What to try

| Try this | What should happen |
|---|---|
| Tap the deck, then **REVEAL** | The answer appears, with **Again**, **Hard**, **Good** and **Easy**. Under each is when you'd see the card next. |
| Grade a card, then tap the undo arrow at the top | The card comes back. |
| Study the audio card | The recording plays when the card appears. It doesn't play again on **REVEAL**. |
| Press the volume keys while it plays | The volume changes. |
| On the Germany card, tap **TYPE ANSWER** and type `berlin` | Your answer is compared with the right one. |
| Tap **MORE** on any card | You can mark the card, or bury or suspend it. |
| Turn the phone on its side | Recall stays upright. |
| Finish the deck | It says "session done", with how many cards you reviewed. |
| Go back to Recall's home screen and tap **SYNC**, then click **Sync** in Anki on the computer | Your reviews from the phone are there, and the deck's counts match. |
| Add a card on the computer, click **Sync**, then tap **SYNC** in Recall | The new card appears on the phone. |
| Turn the phone's Wi-Fi off and study a few cards | Studying still works. Turn Wi-Fi back on and tap **SYNC** to send the reviews. |

Cards you grade **Again**, **Hard** or **Good** come back a few minutes later in the same session, as they do in Anki. To finish a deck quickly, grade everything **Easy**.

## 6. If something goes wrong

To check the connection at any time, tap the gear, then **Test login**. It should say "login ok".

| Recall says | What to do |
|---|---|
| "this phone isn't on the same network as your sync server" | Connect the phone to the Wi-Fi your computer is on. Wi-Fi being turned on isn't enough; check that it has joined the network. |
| "no answer from your sync server" | Check that the computer is awake and the server is running. On Windows, also check that the network is set to **Private**. Some guest and office networks don't let devices reach each other; try a home network or a hotspot. |
| "couldn't reach your sync server" | Check the address for typos. |
| "username or password not accepted" | Enter them again exactly as in step 2. Capital letters matter. |
| "no decks" | The server is empty. Do step 3, then tap **SYNC**. Recall asks which side to keep: choose **Keep the server's copy**, then **Delete this phone's copy**. Nothing is lost, as the phone has no cards yet. |

To see whether the phone can reach the computer at all, open `http://<your computer's IP address>:8080/health` in the browser of another device on the same Wi-Fi. A blank page means the server is answering; an error page means it can't be reached.

## 7. When you're done

- **Option A:** the [recall-server page](https://github.com/ChopinDavid/recall-server) says how to uninstall it, under the details for your computer.
- **Option B:** close the Terminal window. The server's copy of the test cards is in a folder called `.syncserver` in your home folder, which you can delete.
- If you made a test profile in Anki, delete it under **File → Switch Profile**.

## Telling us what you found

Please [open an issue](https://github.com/ChopinDavid/recall-lightos/issues/new) with what you did, what you expected and what happened. If a card looks wrong, a photo of the phone and the same card in Anki on the computer help most.

Some things are known not to work yet: cards that rely on scripts or complex page layouts, full math typesetting, and text-to-speech audio.
