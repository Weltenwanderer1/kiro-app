# Custom wake word: assessment (0.10, not built)

Question from `docs/SPEC-0.10.md`: could the user choose their own wake word with the sherpa-onnx keyword spotter the app ships
(`sherpa-onnx-kws-zipformer-gigaspeech-3.3M-2024-01-01`, English, int8, about 5 MB in the APK)?

## What the model needs

The spotter does not take words. `assets/kws/keywords.txt` holds **BPE pieces** (the model's `tokens.txt` vocabulary), one phrase
per line, for example `▁HE Y ▁K IR O @HEY_KIRO`. Turning text into pieces is done offline today with the model archive's
`bpe.model` (sentencepiece), and `KeywordsFileTest` checks that every piece exists in `tokens.txt`.

## Feasibility

| Step | Verdict |
|---|---|
| Ship `bpe.model` (about 250 KB) or a vocab file with the app | Easy. The archive is Apache-2.0 like the rest. |
| Encode a typed name into pieces on the phone | Possible two ways: a small BPE/unigram encoder in Kotlin (no sentencepiece library for Android is bundled), or sherpa-onnx's own text encoding (`OnlineModelConfig.modelingUnit` / `bpeVocab` exist in the 2.0.3 Kotlin API; whether the keyword spotter applies them to `keywords.txt` was **not verified**). A small test on a device or in the JVM would settle it. |
| Write the result to a file the spotter reads | The spotter reads `keywordsFile` through the asset manager today; a user file needs a file-path load (`newFromFile` exists in the native layer). Small change. |
| Make it **recognise** an arbitrary name reliably | **Not solved by encoding.** The model is English. A word is matched through the sounds its pieces imply, so "Hey Kiro" needed eight hand-picked respellings (`HE KIRO`, `HAY KIRO`, `HEY KEERO`, ...) and a threshold, and its hit rate with a real voice is still only measured on the device. An arbitrary name has no such tuning, no grapheme-to-phoneme step is available offline for it, and false triggers rise with short or common-sounding names. |

## Recommendation

Do not build it in 0.10. The code is the small part; the quality is the risk. A wake word that triggers on the wrong sounds or
never triggers is worse than a fixed one that has been tuned. If it is wanted later:

1. Keep "Hey Kiro" as the default and only offer a custom phrase as an advanced option, behind the existing **test mode**.
2. Generate several spellings per name (the current eight lines are the pattern) and let the owner pick the ones that work by
   speaking them in test mode; store the chosen lines in a file in app storage.
3. Require two or more words (a lone name is too easy to trigger) and show the false-start counter that already exists.
4. Measure on the device first with the owner's voice; there is no honest way to judge it from the JVM.

The assistant's **display name** (a setting since 0.10) is independent of this: it only changes what the app shows and says in
its own texts, never what the microphone listens for.
