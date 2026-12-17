# Diňle

Android app that turns books into audiobooks, in Turkmen, Turkish, English and Russian.

- Add a PDF, EPUB, FB2, DOCX or TXT file; the book's language is detected and it is read aloud in that language.
- Reading uses the phone's own offline voices (any installed text-to-speech engine). Voice, speed and a sleep timer can be changed while listening.
- The sentence being read is highlighted, and the position of every book is remembered.
- "Save as audio files" writes each chapter as an .m4a file to `Audiobooks/Dinle/<book>` on the phone.
- The interface is available in Turkmen, Turkish, English and Russian.

Turkmen voice: Google's speech engine has no Turkmen voice. Install the free RHVoice app with its Turkmen voice and Diňle uses it automatically; without it, Turkmen books are read by a Turkish voice.

## Install

Open the latest release on the phone and install the APK.

## Build

Every push to `main` builds and publishes a signed APK through GitHub Actions (`gradle assembleRelease`).

Fonts: Literata and Golos Text (SIL Open Font License).
