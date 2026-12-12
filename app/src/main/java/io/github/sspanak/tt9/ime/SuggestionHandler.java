package io.github.sspanak.tt9.ime;

import android.os.Handler;
import android.os.Looper;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;

import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.WorkerThread;

import java.util.ArrayList;

import io.github.sspanak.tt9.R;
import io.github.sspanak.tt9.db.words.DictionaryLoader;
import io.github.sspanak.tt9.ime.helpers.SuggestionOps;
import io.github.sspanak.tt9.ime.modes.InputModeKind;
import io.github.sspanak.tt9.ui.UI;
import io.github.sspanak.tt9.util.Text;
import io.github.sspanak.tt9.util.TextTools;
import io.github.sspanak.tt9.util.chars.Characters;
import io.github.sspanak.tt9.util.sys.Clipboard;

abstract public class SuggestionHandler extends TypingHandler {
	@Nullable private Handler suggestionHandler;


	@Override
	protected void setInputField(EditorInfo field) {
		super.setInputField(field);
		mindReader.setInputType(inputType);
	}


	private Handler getAsyncHandler() {
		if (suggestionHandler == null) {
			suggestionHandler = new Handler(Looper.getMainLooper());
		}

		return suggestionHandler;
	}


	@Override
	protected void onFinishTyping(boolean willExitInput) {
		if (suggestionHandler != null) {
			suggestionHandler.removeCallbacksAndMessages(null);
			suggestionHandler = null;
		}

		suggestionOps.cancelDelayedAccept();
		suggestionOps.clear();
		mindReader.clearContext();
		super.onFinishTyping(willExitInput);
	}


	private String[] onAcceptPreviousSuggestion() {
		final int lastWordLength = InputModeKind.isABC(mInputMode) ? 1 : mInputMode.getSequenceLength() - 1;
		String lastWord = suggestionOps.getCurrent(mLanguage, lastWordLength);
		if (Characters.PLACEHOLDER.equals(lastWord)) {
			lastWord = "";
		}

		suggestionOps.commitCurrent(false, true);
		if (this instanceof TraditionalT9) ((TraditionalT9) this).recordSwipeT9Chosen(lastWord);
		mInputMode.onAcceptSuggestion(lastWord, true);
		final String[] surroundingText = autoCorrectSpace(
			lastWord,
			textField.getSurroundingStringForAutoAssistance(settings, mInputMode),
			false,
			mInputMode.getFirstKey()
		);
		mInputMode.determineNextWordTextCase(surroundingText[0], -1);
		mindReader.setContext(mInputMode, mLanguage, surroundingText, lastWord);

		return surroundingText;
	}


	@Override
	protected void onAcceptSuggestionsDelayed(String word) {
		onAcceptSuggestionManually(word, -1);
		forceShowWindow();
		refreshSwipeT9AbcWord();
	}


	public void onAcceptSuggestionManually(String word, int fromKey) {
		if (this instanceof TraditionalT9) ((TraditionalT9) this).recordSwipeT9Chosen(word);
		mInputMode.onAcceptSuggestion(word);
		if (Clipboard.contains(word)) {
			Clipboard.copy(this, word);
		}

		if (!word.isEmpty()) {
			String[] surroundingText = autoCorrectSpace(
				word,
				textField.getSurroundingStringForAutoAssistance(settings, mInputMode),
				true,
				fromKey
			);

			mInputMode.determineNextWordTextCase(surroundingText[0], -1);
			updateShiftState(surroundingText[0], false, false);
			resetKeyRepeat();
			guessNextWord(surroundingText, word);
		}

		if (isSwipeEmoji(word)) {
			ensureEmojiSpacing(word);
		}
		if (!Characters.getSpace(mLanguage).equals(word)) {
			waitForSpaceTrimKey();
		}
	}

	/** The emoji tray commits via SuggestionOps, not TypingHandler.onText(). */
	private void ensureEmojiSpacing(String emoji) {
		InputConnection connection = getCurrentInputConnection();
		if (connection == null) return;
		String before = textField.getStringBeforeCursor();
		int start = before.lastIndexOf(emoji);
		if (start < 0) return;
		String tail = before.substring(start + emoji.length());
		if (!tail.isEmpty() && !tail.equals(" ")) return;
		String prefix = before.substring(0, start);
		boolean addBefore = !prefix.isEmpty() && !Character.isWhitespace(prefix.charAt(prefix.length()-1));
		CharSequence next = connection.getTextAfterCursor(1, 0);
		boolean addAfter = tail.isEmpty() && (next == null || next.length() == 0 || !Character.isWhitespace(next.charAt(0)));
		if (!addBefore && !addAfter) return;
		connection.beginBatchEdit();
		try {
			connection.deleteSurroundingText(emoji.length() + tail.length(), 0);
			connection.commitText((addBefore ? " " : "") + emoji + tail + (addAfter ? " " : ""), 1);
		} finally {
			connection.endBatchEdit();
		}
	}



	@NonNull
	@Override
	public SuggestionOps getSuggestionOps() {
		return suggestionOps;
	}


	/**
	 * Ask the InputMode to load suggestions for the current state. No action is taken if the dictionary
	 * is still loading. Note that onComplete is called even if the loading was skipped.
	 */
	@Override
	public void getSuggestions(double loadingId, @Nullable String currentWord, @Nullable Runnable onComplete) {
		if (InputModeKind.isPredictive(mInputMode) && DictionaryLoader.isRunning()) {
			mInputMode.reset();
			UI.toastShortSingle(this, R.string.dictionary_loading_please_wait);
			if (onComplete != null) {
				onComplete.run();
			}
		} else {
			mInputMode
				.setOnSuggestionsUpdated(() -> handleSuggestionsAsync(loadingId, onComplete))
				.loadSuggestions(currentWord == null ? suggestionOps.getCurrent() : currentWord);
		}
	}


	@WorkerThread
	public void handleSuggestionsAsync() {
		handleSuggestionsAsync(0, null);
	}


	@WorkerThread
	protected void handleSuggestionsAsync(double loadingId, @Nullable Runnable onComplete) {
		final Handler handler = getAsyncHandler();
		handler.removeCallbacksAndMessages(null);
		handler.post(() -> handleSuggestions(loadingId, onComplete));
	}


	@MainThread
	protected void handleSuggestions(double loadingId, @Nullable Runnable onComplete) {
		// Second pass, analyze the available suggestions and decide if combining them with the
		// last key press makes up a compound word like: (it)'s, (I)'ve, l'(oiseau), or it is
		// just the end of a sentence, like: "word." or "another?"
		String[] surroundingText = null;
		if (mInputMode.shouldAcceptPreviousSuggestion(suggestionOps.getCurrent())) {
			surroundingText = onAcceptPreviousSuggestion();
		}

		// Swipe-T9 v0.2.28: no dictionary word for the typed keys -> refuse the last key instead of adding letter salad
		if (this instanceof TraditionalT9 && ((TraditionalT9) this).swipeT9RejectUnknownKey()) {
			if (onComplete != null) onComplete.run();
			return;
		}

		ArrayList<String> suggestions = mInputMode.getSuggestions();
        if (this instanceof TraditionalT9) {
            suggestions = ((TraditionalT9) this).mergeSwipeT9Extras(suggestions);
            if (InputModeKind.isPredictive(mInputMode)) {
                suggestions = io.github.sspanak.tt9.ui.main.swipe.SwipeT9Blocklist.filter(this, suggestions);
            }
            ((TraditionalT9) this).recordSwipeT9ShownSuggestions(suggestions);
        }
		suggestionOps.set(suggestions, mInputMode.getRecommendedSuggestionIdx(), mInputMode.containsGeneratedSuggestions());

		// either accept the first one automatically (when switching from punctuation to text
		// or vice versa), or schedule auto-accept in N seconds (in ABC mode)
		if (suggestionOps.scheduleDelayedAccept(mInputMode.getAutoAcceptTimeout())) {
			if (onComplete != null) {
				onComplete.run();
			}
			return;
		}

		// We have not accepted anything yet, which means the user is composing a word.
		// put the first suggestion in the text field, but cut it off to the length of the sequence
		// (the count of key presses), for a more intuitive experience.
		String trimmedWord;

		if (InputModeKind.isRecomposing(mInputMode)) {
			// highlight the current letter, when editing a word
			trimmedWord = mInputMode.getWordStem() + suggestionOps.getCurrent();
			appHacks.setComposingTextPartsWithHighlightedJoining(trimmedWord, mInputMode.getRecomposingSuffix());
		} else {
			// or highlight the stem, when filtering
			trimmedWord = suggestionOps.getCurrent(mLanguage, mInputMode.getSequenceLength());
			appHacks.setComposingTextWithHighlightedStem(trimmedWord, mInputMode.getWordStem(), mInputMode.isStemFilterFuzzy());
		}

		// append guesses from the MindReader
		if (loadingId != 0 && loadingId == mindReader.getLoadingId()) {
			handleOrWaitForGuesses();
		}

		onAfterSuggestionsHandled(onComplete, surroundingText, trimmedWord, suggestions.isEmpty());
	}


	private void onAfterSuggestionsHandled(@Nullable Runnable callback, @Nullable String[] surroundingText, @Nullable String trimmedWord, boolean noSuggestions) {
		final String shiftStateContext = surroundingText != null ? surroundingText[0] + trimmedWord : trimmedWord;
		if (noSuggestions) {
			updateShiftStateDebounced(shiftStateContext, true, false);
		} else {
			updateShiftStateDebounced(shiftStateContext, false, true);
		}

		forceShowWindow();
		if (InputModeKind.isABC(mInputMode) && mainView != null && mainView.getView() != null) {
			mainView.getView().postDelayed(this::refreshSwipeT9AbcWord, 100);
		} else {
			refreshSwipeT9AbcWord();
		}

		if (callback != null) {
			callback.run();
		}
	}


	@Override
	protected void autoCompleteOnNumber(double loadingId, @NonNull String[] surroundingText, @Nullable String lastWord, int number) {
		if (mLanguage.hasLettersOnAllKeys() || mLanguage.isTranscribed()) {
			return;
		}

		if (mLanguage.hasSpaceBetweenWords()) {
			autoCompleteOnNumberRegularLanguage(loadingId, surroundingText, lastWord, number);
		} else {
			autoCompleteOnNumberNoSpaceLanguage(loadingId, surroundingText, number);
		}
	}


	private void autoCompleteOnNumberNoSpaceLanguage(double loadingId, @NonNull String[] surroundingText, int number) {
		if (mInputMode.getSequenceLength() == 1) {
			autoCompleteWord(loadingId, surroundingText, number);
		}
	}


	private void autoCompleteOnNumberRegularLanguage(double loadingId, @NonNull String[] surroundingText, @Nullable String lastWord, int number) {
		if (mInputMode.getSequenceLength() != 1 || new Text(mLanguage, surroundingText[1]).startsWithWord()) {
			mindReader.clearContext();
			return;
		}

		if (surroundingText[0].isEmpty() || Characters.getSpace(mLanguage).equals(lastWord) || TextTools.endsWithSpace(surroundingText[0])) {
			autoCompleteWord(loadingId, surroundingText, number);
		}
	}


	private void autoCompleteWord(double loadingId, @NonNull String[] surroundingText, int number) {
		mindReader
			.setCurrentGuessHandler(null)
			.setTextCase(mInputMode.getTextCaseRaw())
			.setLanguage(mLanguage)
			.complete(loadingId, mInputMode, surroundingText, number);
	}


	@Override
	protected void guessNextWord(@NonNull String[] surroundingText, @Nullable String lastWord) {
		mindReader
			.setTextCase(mInputMode.getTextCaseRaw())
			.setLanguage(mLanguage)
			.guess(mInputMode, surroundingText, lastWord, this::handleGuessesAsync);
	}


	@WorkerThread
	private void handleGuessesAsync() {
		final Handler handler = getAsyncHandler();
		handler.removeCallbacks(this::handleGuesses);
		handler.post(this::handleGuesses);
	}


	@MainThread
	private boolean handleGuesses() {
		final ArrayList<String> guesses = mindReader.getGuesses();
		if (guesses.isEmpty()) {
			return false;
		}

		suggestionOps.cancelDelayedAccept();
		suggestionOps.addGuesses(guesses);
		if (!settings.getMindReadingSortPredictionsLast()) {
			appHacks.setComposingText(guesses.get(0));
		}

		return true;
	}


	@MainThread
	private void handleOrWaitForGuesses() {
		if (!handleGuesses()) {
			mindReader.setCurrentGuessHandler(this::handleGuessesAsync);
		}
	}


	@Override
	protected boolean shouldAcceptGuessesOnNumber(int number) {
		return number == 0 && !mLanguage.hasLettersOnAllKeys() && suggestionOps.containsOnlyGuesses();
	}
}
