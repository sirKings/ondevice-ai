# Bounded ASCII WordPiece tokenizer

This module supplies one explicit preprocessing profile for the native embedding
adapter. It supports ASCII space through tilde plus tab, CR, and LF. Other Unicode
input and controls fail with `UNSUPPORTED_TEXT`; they are not silently normalized
or replaced. The vocabulary itself supports bounded valid Unicode entries so
ordinary BERT vocabulary files can retain their complete original token order.

```kotlin
val vocabulary = WordPieceVocabulary(verifiedVocabularyLines)
val tokenizer = BertWordPieceTokenizer(vocabulary, lowerCase = true)
val ids = tokenizer.encode("Local document text", maxTokens = 256)
```

`verifiedVocabularyLines` means application-supplied, correctly decoded vocabulary
entries in model order. File installation and text loading remain host-owned.
No trimming, sorting, or normalization occurs when constructing the vocabulary.
The four required tokens are `[PAD]`, `[UNK]`, `[CLS]`, and `[SEP]`.

Encoding lowercases ASCII letters when configured, splits ASCII whitespace and
punctuation, and applies greedy longest-match WordPiece with `##` continuation.
If any continuation fails, or the word exceeds its configured limit (default
100 characters), that entire word becomes one unknown token. Input literal
special-token spellings follow the same punctuation rules as ordinary text.
This is not a general Hugging Face `tokenizer.json` or AddedToken implementation.

Every result includes CLS and SEP. Both count toward the exact 2..512-token budget.
Excess tokens or source text above 16,384 characters fail with `CONTEXT_EXCEEDED`;
encoding never truncates or pads. `TokenizationException` carries a safe reason
without source text. Invalid programmer configuration uses `IllegalArgumentException`.

The vocabulary permits at most 65,536 unique entries, 256 UTF-16 characters per
entry, and 4 Mi UTF-16 characters in aggregate. Size bounds are checked before
copies and lookup maps are allocated. Input collections and returned arrays are
copied. Domain-separated, length-prefixed SHA-256 identities bind vocabulary
order, case behavior, word limit, and the versioned ASCII algorithm. Model and
query/document formatting identities must be included separately by the provider.

Common tests run on JVM, Android host, and iOS simulator. Authored vocabulary
goldens verify token IDs, punctuation, special-token accounting, longest-match
and whole-unknown behavior, boundaries, Unicode rejection, and stable hashes.
They do not establish general model/tokenizer compatibility or embedding quality.

References: [BERT tokenization reference](https://github.com/google-research/bert/blob/master/tokenization.py),
[WordPiece implementation](https://github.com/huggingface/tokenizers/blob/v0.23.3/tokenizers/src/models/wordpiece/mod.rs).
