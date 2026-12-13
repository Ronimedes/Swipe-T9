package io.github.sspanak.tt9.ime;

import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.inputmethod.EditorInfo;

import androidx.annotation.NonNull;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;

import io.github.sspanak.tt9.db.DataStore;
import io.github.sspanak.tt9.db.words.DictionaryLoader;
import io.github.sspanak.tt9.hacks.InputType;
import io.github.sspanak.tt9.ime.modes.InputModeKind;
import io.github.sspanak.tt9.languages.LanguageCollection;
import io.github.sspanak.tt9.preferences.settings.SettingsStore;
import io.github.sspanak.tt9.ui.UI;
import io.github.sspanak.tt9.ui.main.swipe.SwipeT9Memory;
import io.github.sspanak.tt9.ui.main.swipe.SwipeT9History;
import java.util.ArrayList;
import io.github.sspanak.tt9.util.Text;
import io.github.sspanak.tt9.ime.modes.InputMode;
import io.github.sspanak.tt9.util.Logger;
import io.github.sspanak.tt9.util.SupremeExecutor;
import io.github.sspanak.tt9.util.sys.DeviceInfo;
import io.github.sspanak.tt9.util.sys.SystemSettings;

public class TraditionalT9 extends PremiumHandler {
	private static final String LOG_TAG = "MAIN";
    private long pendingSwipeLogId = -1;
    private int pendingSwipeSequenceLength = -1;
    // v0.2.9: which history entry waits for the word the user finally takes.
    private long chosenSwipeLogId = -1;
    // Swipe-T9 v0.2.8: more words from alternative readings of the same trace.
    @NonNull private final Handler swipeLookupHandler = new Handler(Looper.getMainLooper());
    private int swipeLookupToken = 0;
    private ArrayList<String> swipeExtraWords = null;
    private int swipeExtraSequenceLength = -1;

	private Future<?> asyncInitThread;

	@NonNull private final Handler backgroundTasks = new Handler(Looper.getMainLooper());
	@NonNull private final Handler zombieDetector = new Handler(Looper.getMainLooper());
	@NonNull private final Handler heartbeatDetector = new Handler(Looper.getMainLooper());
	private boolean isDead = false;
	private int zombieChecks = 0;

	// A String to be committed after successfully starting in an input field.
	@NonNull private final StringBuffer onAfterStartText = new StringBuffer();


	@Override
	public View onCreateInputView() {
		// This may get called even when not switching IMEs, but we can't reuse the previous view
		// because it will cause: "IllegalStateException: The specified child already has a parent"
		mainView.forceCreate();
		initTray();
		statusBar.setText(mInputMode);
		suggestionOps.set(mInputMode.getSuggestions(), mInputMode.containsGeneratedSuggestions());
		mainView.render();
		refreshSwipeT9AbcWord();

		return mainView.getView();
	}


	@Override
	public void onComputeInsets(Insets outInsets) {
		super.onComputeInsets(outInsets);
		if (settings.clearInsets() && shouldBeVisible()) {
			// otherwise the MainView wouldn't show up on Sonim XP3900,
			// or it expands the application window past the edge of the screen
			outInsets.contentTopInsets = 0;
		}
	}


	@Override
	public void onStartInput(EditorInfo inputField, boolean restarting) {
		android.util.Log.i("tt9/SwipeT9", "Feld geöffnet: " + (inputField == null ? "?" : inputField.packageName + " typ=" + inputField.inputType) + " restart=" + restarting);
		Logger.i(
			LOG_TAG,
			"===> Start Up; packageName: " + inputField.packageName + " inputType: " + inputField.inputType + " actionId: " + inputField.actionId + " imeOptions: " + inputField.imeOptions + " privateImeOptions: " + inputField.privateImeOptions + " extras: " + inputField.extras
		);
		onStart(inputField, restarting);
	}


	@Override
	public void onStartInputView(EditorInfo inputField, boolean restarting) {
		android.util.Log.i("tt9/SwipeT9", "Tastatur soll erscheinen: " + (inputField == null ? "?" : inputField.packageName) + " restart=" + restarting);
		onStart(inputField, restarting);
	}


	@Override
	public void onFinishInputView(boolean finishingInput) {
		android.util.Log.i("tt9/SwipeT9", "Tastatur ausgeblendet, Feld beendet=" + finishingInput);
		super.onFinishInputView(finishingInput);
		io.github.sspanak.tt9.ui.main.keys.SwipeT9SymbolPopup.dismiss();
		io.github.sspanak.tt9.ui.main.keys.SwipeT9WordMenu.dismiss();
		io.github.sspanak.tt9.ui.main.keys.SwipeT9EmojiPopup.dismiss();
		onFinishTyping(finishingInput);
	}


	@Override
	public void onWindowShown() {
		super.onWindowShown();
		android.util.Log.i("tt9/SwipeT9", "Tastaturfenster sichtbar");
	}


	@Override
	public void onWindowHidden() {
		super.onWindowHidden();
		android.util.Log.i("tt9/SwipeT9", "Tastaturfenster verborgen");
	}


	@Override
	public void onFinishInput() {
		super.onFinishInput();
		onStop();
	}


	@Override
	public int onStartCommand(Intent intent, int flags, int startId) {
		int result = super.onStartCommand(intent, flags, startId);

		final String command = intent != null ? intent.getStringExtra(UI.COMMAND) : null;

		switch (command == null ? "" : command) {
			case UI.COMMAND_WAKEUP_MAIN -> forceShowWindow();
			case UI.COMMAND_PRINT_VOICE_INPUT -> {
				final String text = intent.getStringExtra(UI.COMMAND_PRINT_VOICE_INPUT_TEXT);
				if (text != null) {
					onAfterStartText.append(text);
				}
			}
		}

		return result;
	}


	@Override
	protected void onInit() {
		isDead = false;
		zombieChecks = 0;
		settings.setDemoMode(false);
		Logger.setLevel(settings.getLogLevel());

		asyncInitThread = asyncInitThread == null ? SupremeExecutor.submit(this::runHeavyInitTasks) : asyncInitThread;

		super.onInit();
	}


	@Override
	protected boolean onStart(EditorInfo field, boolean restarting) {
		Logger.setLevel(settings.getLogLevel());

		if (SystemSettings.isTT9Selected(this)) {
			startHeartbeatCheck();
		} else {
			if (zombieChecks == 0) {
				startZombieCheck();
			}
			return false;
		}

		try {
			if (asyncInitThread != null && !asyncInitThread.isCancelled() && !asyncInitThread.isDone()) {
				asyncInitThread.get();
			}
		} catch (InterruptedException | ExecutionException e) {
			Logger.w(LOG_TAG, "Async initialization failed. " + e.getMessage() + ". Retrying on main thread.");
			runHeavyInitTasks();
		} finally {
			asyncInitThread = null;
		}

		appHacks.onBeforeStart(this, settings, mLanguage, field, mInputMode, suggestionOps, restarting);

		if (isDead || !super.onStart(field, restarting)) {
			getDisplayTextCase();
			setStatusIcon(mInputMode, mLanguage);
			return false;
		}

		if (InputModeKind.isPassthrough(mInputMode)) {
			onStop();
		}	else {
			backgroundTasks.removeCallbacksAndMessages(null);
			initUi(mInputMode);
		}

		onAfterStart(field);

		return true;
	}


	private void onAfterStart(EditorInfo field) {
		final InputType newInputType = new InputType(this, field);

		if (newInputType.isText()) {
			DataStore.loadWordPairs(LanguageCollection.getAll(settings.getEnabledLanguageIds()));
		}

		if (!newInputType.isUs()) {
			DictionaryLoader.autoLoad(this, settings, mLanguage);
		}

		if (onAfterStartText.length() > 0) {
			onText(onAfterStartText.toString(), false);
			onAfterStartText.setLength(0);
		}
	}


	@Override
	protected void onStop() {
		stopVoiceInput();
		onFinishTyping(true);
		statusBar.setText(mInputMode);

		if (isInputViewShown()) {
			updateInputViewShown();
		}

		if (SystemSettings.isTT9Selected(this)) {
			backgroundTasks.removeCallbacksAndMessages(null);
			backgroundTasks.postDelayed(this::runBackgroundTasks, SettingsStore.WORD_BACKGROUND_TASKS_DELAY);
		}

		if (zombieChecks == 0) {
			startZombieCheck();
		}

		stopHeartbeatCheck();
	}


	@Override
	protected void onFinishTyping(boolean willExitInput) {
		super.onFinishTyping(willExitInput);
		getDisplayTextCase();
		setStatusIcon(mInputMode, mLanguage);
	}


	/**
	 * On Android 11+ onStop() and onDestroy() are sometimes not called when the user switches to a
	 * different IME. Here we attempt to detect if we are disabled, then hide and kill ourselves.
	 */
	private void startHeartbeatCheck() {
		if (!SystemSettings.isTT9Selected(this)) {
			onZombie();
		} else if (!isDead && !InputModeKind.isPassthrough(mInputMode)) {
			heartbeatDetector.postDelayed(this::startHeartbeatCheck, SettingsStore.ZOMBIE_HEARTBEAT_INTERVAL);
			Logger.v(LOG_TAG, "===> Heart is beating");
		}
	}


	private void stopHeartbeatCheck() {
		if (!DeviceInfo.AT_LEAST_ANDROID_10 || heartbeatDetector.hasCallbacks(this::startHeartbeatCheck)) {
			heartbeatDetector.removeCallbacksAndMessages(null);
			Logger.d(LOG_TAG, "===> Heartbeat check stopped");
		}
	}


	/**
	 * Similar to the heartbeat check, but detects if we are on when invisible or after re-init.
	 */
	private void startZombieCheck() {
		if (zombieChecks > 0 && !SystemSettings.isTT9Selected(this)) {
			zombieChecks = 0;
			onZombie();
			return;
		}

		if (!isDead && ++zombieChecks < SettingsStore.ZOMBIE_CHECK_MAX) {
			zombieDetector.postDelayed(this::startZombieCheck, SettingsStore.ZOMBIE_CHECK_INTERVAL);
		} else {
			Logger.d(LOG_TAG, "Not a zombie after " + zombieChecks + " checks");
			zombieChecks = 0;
		}
	}


	private void onZombie() {
		if (isDead) {
			Logger.w(LOG_TAG, "===> Already dead. Cannot kill self.");
			return;
		}

		Logger.w(LOG_TAG, "===> Killing self");
		requestHideSelf(0);
		cleanUp();
		stopSelf();
		isDead = true;
	}


	@Override
	protected void cleanUp() {
		stopHeartbeatCheck();
		zombieDetector.removeCallbacksAndMessages(null);
		zombieChecks = SettingsStore.ZOMBIE_CHECK_MAX;
		backgroundTasks.removeCallbacksAndMessages(null);
		super.cleanUp();
		setInputField(null);
		Logger.d(LOG_TAG, "===> Final cleanup completed");
	}


	@Override
	public void onDestroy() {
		if (isDead) {
			Logger.w(LOG_TAG, "===> Already dead. Not destroying self.");
			return;
		}

		cleanUp();
		isDead = true;

		try {
			super.onDestroy();
		} catch (Exception e) {
			if (mainView != null && mainView.getView() != null) {
				Logger.e(LOG_TAG, "===> MainView destroy failed: " + e.getMessage() + ". Destroying manually.");
				mainView.destroy();
			}
		}

		Logger.d(LOG_TAG, "===> Shutdown completed");
	}


	@Override
	public void onTimeout(int startId) {
		onZombie();
		super.onTimeout(startId);
	}


	/** Swipe-T9 first test: apply a detected digit sequence via the existing T9 word engine. */
	public boolean onSwipeT9Sequence(String digits) {
		return onSwipeT9Sequence(digits, null);
	}

    public boolean onSwipeT9Sequence(String digits, float[] drawing) {
        return onSwipeT9Sequence(digits, drawing, -1);
    }

    public boolean isSwipeT9DiagnosticAllowed() {
        EditorInfo info = getCurrentInputEditorInfo();
        return isSwipeT9Allowed() && (inputType == null || !inputType.isPassword())
                && (info == null || (info.imeOptions & EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING) == 0);
    }

    /** v0.2.9: remembers in the swipe log which word the user accepted after a swipe. */
    public void recordSwipeT9Chosen(String word) {
        noteSwipeT9Replacement(word, chosenSwipeLogId >= 0);
        if (chosenSwipeLogId < 0) return;
        long id = chosenSwipeLogId;
        chosenSwipeLogId = -1;
        if (word == null || word.trim().isEmpty()) return;
        SwipeT9History.setChosen(this, id, word.trim(), false);
        SwipeT9History.countRank(this, id, word.trim());
        io.github.sspanak.tt9.ui.main.swipe.SwipeT9Favorites.add(this, word.trim());
        lastChosenSwipeLogId = id;
        lastChosenSwipeTime = System.currentTimeMillis();
    }

    private long lastChosenSwipeLogId = -1;
    // v0.2.13 correction log: the last swiped word (until a new word starts) and a deleted one.
    private long correctableSwipeLogId = -1;
    private long awaitingReplacementLogId = -1;

    private void noteSwipeT9Replacement(String word, boolean swiped) {
        if (word != null) io.github.sspanak.tt9.ui.main.swipe.SwipeT9Favorites.add(this, word);
        if (awaitingReplacementLogId < 0 || word == null || word.trim().isEmpty()) return;
        long id = awaitingReplacementLogId;
        awaitingReplacementLogId = -1;
        // v0.2.16: only a word starting on the same or a neighbouring key is a real correction.
        org.json.JSONObject entry = SwipeT9History.find(this, id);
        String raw = entry == null ? "" : entry.optString("digits", "");
        String seq = null;
        try { if (mLanguage != null) seq = mLanguage.getDigitSequenceForWord(word.trim()); } catch (Exception ignored) {}
        if (raw.isEmpty() || seq == null || seq.isEmpty() || !isNeighbourKey(raw.charAt(0) - '0', seq.charAt(0) - '0')) return;
        SwipeT9History.setReplacement(this, id, word.trim(), swiped);
    }

    private static boolean isNeighbourKey(int a, int b) {
        if (a < 1 || a > 9 || b < 1 || b > 9) return false;
        return Math.abs((a - 1) / 3 - (b - 1) / 3) <= 1 && Math.abs((a - 1) % 3 - (b - 1) % 3) <= 1;
    }
    private long lastChosenSwipeTime = 0;

    @Override
    protected void onSwipeT9WordAccepted(String word) {
        recordSwipeT9Chosen(word);
    }

    @Override
    protected void onSwipeT9Selected(String word, boolean learned) {
        boolean fresh = System.currentTimeMillis() - lastChosenSwipeTime < 2000;
        boolean viaLast = lastChosenSwipeLogId >= 0 && fresh;
        long id = viaLast ? lastChosenSwipeLogId : chosenSwipeLogId;
        if (!viaLast) noteSwipeT9Replacement(word, id >= 0);
        lastChosenSwipeLogId = -1;
        chosenSwipeLogId = -1;
        if (id < 0 || word == null || word.trim().isEmpty()) return;
        SwipeT9History.setChosen(this, id, word.trim(), learned);
        io.github.sspanak.tt9.ui.main.swipe.SwipeT9Favorites.add(this, word.trim());
        if (!viaLast) SwipeT9History.countRank(this, id, word.trim());
    }

    public void recordSwipeT9ShownSuggestions(ArrayList<String> suggestions) {
        if (pendingSwipeLogId < 0 || mInputMode == null) return;
        if (mInputMode.getSequenceLength() < pendingSwipeSequenceLength) return;
        SwipeT9History.updateCandidates(this, pendingSwipeLogId, "shown", suggestions);
        pendingSwipeLogId = -1;
    }

    /**
     * Swipe-T9 v0.2.8: the decoder gives several readings of one trace. All of them are looked
     * up in the dictionary (in the background, without disturbing live suggestions). The best
     * reading that has words is typed as usual; words from the other readings are appended to
     * the suggestion bar, so the user can pick and the swipe memory can learn from that choice.
     */
    public void onSwipeT9Candidates(String raw, ArrayList<String> candidates, ArrayList<Float> costs,
                                    io.github.sspanak.tt9.ui.main.swipe.SwipeT9Decoder.Segments segments, float[] drawing, long logId) {
        if (raw == null || raw.isEmpty() || !isSwipeT9Allowed() || mLanguage == null) return;
        String language = mLanguage.getLocale().getLanguage();
        if (candidates == null || candidates.isEmpty()
                || (drawing != null && SwipeT9Memory.match(this, language, drawing) != null)) {
            onSwipeT9Sequence(raw, drawing, logId);
            return;
        }
        final ArrayList<String> sequences = new ArrayList<>(candidates);
        final ArrayList<Float> sequenceCosts = costs == null ? new ArrayList<>() : new ArrayList<>(costs);
        if (!sequences.contains(raw)) { sequences.add(raw); sequenceCosts.add(4f); }
        final int token = ++swipeLookupToken;
        final io.github.sspanak.tt9.languages.Language lang = mLanguage;
        DataStore.getRankedWordsForSwipe(
            ranked -> swipeLookupHandler.post(() -> applySwipeT9Lookup(token, ranked, drawing, logId)),
            lang, segments, sequences, sequenceCosts, 6, 40
        );
    }

    /**
     * v0.2.11: the words come ranked by reading likelihood AND frequency. The best word's own
     * digit sequence is typed, so it is first in the bar; the other ranked words follow.
     * If nothing fits, nothing is typed (no more "w, x, y, z").
     */
    private void applySwipeT9Lookup(int token, ArrayList<String> ranked, float[] drawing, long logId) {
        if (token != swipeLookupToken || !isSwipeT9Allowed() || mInputMode == null || mLanguage == null) return;
        ArrayList<String> words = new ArrayList<>();
        for (String w : ranked) {
            if (w != null && !io.github.sspanak.tt9.ui.main.swipe.SwipeT9Blocklist.isBlocked(this, w)) words.add(w);
        }
        words = io.github.sspanak.tt9.ui.main.swipe.SwipeT9Favorites.sort(this, words);
        String best = null;
        for (String w : words) {
            try {
                best = mLanguage.getDigitSequenceForWord(w);
                if (best != null && !best.isEmpty() && best.matches("[2-9]+")) break;
                best = null;
            } catch (Exception ignored) {
                best = null;
            }
        }
        if (logId != -1 && isSwipeT9DiagnosticAllowed()) {
            SwipeT9History.updateDecoder(this, logId, best == null ? "" : best, new ArrayList<>(), words);
        }
        if (best == null) {
            swipeExtraWords = null;
            // v0.2.14: keep it in the correction log; the next word written is what was meant.
            if (logId != -1 && isSwipeT9DiagnosticAllowed()) {
                SwipeT9History.markNoSuggestion(this, logId);
                awaitingReplacementLogId = logId;
                correctableSwipeLogId = -1;
                chosenSwipeLogId = -1;
            }
            return;
        }
        prepareSwipeT9WordStart();
        swipeExtraWords = words;
        swipeExtraSequenceLength = mInputMode.getSequenceLength() + best.length();
        onSwipeT9Sequence(best, drawing, logId);
    }

    /** Puts the ranked swipe words first, then whatever T9 offers for the typed sequence. */
    public ArrayList<String> mergeSwipeT9Extras(ArrayList<String> suggestions) {
        if (swipeExtraWords == null || mInputMode == null) return suggestions;
        int length = mInputMode.getSequenceLength();
        if (length == 0 || length > swipeExtraSequenceLength) {
            swipeExtraWords = null;
            return suggestions;
        }
        if (length != swipeExtraSequenceLength) return suggestions;
        ArrayList<String> merged = new ArrayList<>();
        int textCase = mInputMode.getTextCaseRaw();
        for (String word : swipeExtraWords) {
            String shown = textCase == InputMode.CASE_CAPITALIZE || textCase == InputMode.CASE_UPPER
                ? new Text(mLanguage, word).toTextCase(textCase) : word;
            if (!containsIgnoreCase(merged, shown)) merged.add(shown);
        }
        for (String s : suggestions) {
            if (s != null && !containsIgnoreCase(merged, s)) merged.add(s);
        }
        if (textCase != InputMode.CASE_CAPITALIZE && textCase != InputMode.CASE_UPPER) {
            applySwipeT9NounCase(merged, suggestions);
        }
        return merged;
    }

    /**
     * v0.2.28: when no dictionary word matches the typed keys, the last key is not taken.
     * The word stays at the last matching state; a short vibration and a red flash tell the user.
     */
    boolean swipeT9RejectUnknownKey() {
        if (feedingSwipeDigits || swipeExtraWords != null || !InputModeKind.isPredictive(mInputMode)) return false;
        if (!mInputMode.hasNoDictionaryMatch()) return false;
        if (mInputMode.getSequenceLength() < 2) return false;
        if (!mInputMode.onBackspace()) return false;
        swipeT9SignalRejected();
        getSuggestions(0, null, null);
        return true;
    }

    private android.view.View swipeT9FlashBar = null;

    /** v0.2.29: make sure the red flash never stays (e.g. when the view was rebuilt meanwhile). */
    void swipeT9ClearFlash() {
        if (swipeT9FlashBar != null) {
            swipeT9FlashBar.setForeground(null);
            swipeT9FlashBar = null;
        }
    }

    private void swipeT9SignalRejected() {
        if (mainView == null || mainView.getView() == null) return;
        final android.view.View root = mainView.getView();
        root.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS,
            android.view.HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING);
        final android.view.View bar = root.findViewById(io.github.sspanak.tt9.R.id.status_bar_container);
        if (bar == null) return;
        bar.setForeground(new android.graphics.drawable.ColorDrawable(0x66E53935));
        bar.postDelayed(() -> bar.setForeground(null), 250);
        swipeT9FlashBar = bar;
    }

    /** v0.2.27: words that usually come right before a noun ("das Essen", "vielen Dank"). */
    private static final java.util.Set<String> SWIPE_NOUN_BEFORE = new java.util.HashSet<>(java.util.Arrays.asList(
        "der", "die", "das", "den", "dem", "des", "ein", "eine", "einen", "einem", "einer", "eines",
        "kein", "keine", "keinen", "keinem", "keiner", "keines", "zum", "zur", "beim", "im", "am", "vom", "ins", "ans",
        "mein", "meine", "meinen", "meinem", "meiner", "dein", "deine", "deinen", "deinem", "deiner",
        "sein", "seine", "seinen", "seinem", "seiner", "unser", "unsere", "unseren", "unserem", "euer", "eure",
        "dieser", "diese", "diesen", "diesem", "dieses", "jeder", "jede", "jeden", "jedem", "jedes",
        "vielen", "lieben", "liebe", "herzlichen", "besten", "schönen", "guten", "gute", "frohe", "frohes"
    ));

    /** v0.2.27: words that usually come right before a verb or adjective ("wir essen", "zu laufen"). */
    private static final java.util.Set<String> SWIPE_VERB_BEFORE = new java.util.HashSet<>(java.util.Arrays.asList(
        "ich", "du", "er", "es", "wir", "man", "zu", "nicht", "kann", "muss", "will", "soll", "darf", "mag",
        "können", "müssen", "wollen", "sollen", "dürfen", "sehr", "so", "ganz", "auch"
    ));

    /**
     * v0.2.27: a word that exists in both forms (essen/Essen, dank/Dank, morgen/Morgen) is offered in the form
     * that fits the word before it. Words that only exist in one form keep their dictionary spelling.
     */
    private void applySwipeT9NounCase(ArrayList<String> merged, ArrayList<String> sameSequence) {
        if (merged.isEmpty() || mLanguage == null || !"de".equals(mLanguage.getLocale().getLanguage())) return;
        String before = textField == null ? "" : textField.getStringBeforeCursor(60);
        if (before == null) return;
        int len = mInputMode.getSequenceLength();
        if (before.length() >= len) before = before.substring(0, before.length() - len);
        String[] parts = before.trim().split("\\s+");
        if (parts.length == 0) return;
        String prev = parts[parts.length - 1].replaceAll("[^\\p{L}]", "").toLowerCase(java.util.Locale.GERMAN);
        boolean noun = SWIPE_NOUN_BEFORE.contains(prev);
        boolean verb = !noun && SWIPE_VERB_BEFORE.contains(prev);
        if (!noun && !verb) return;
        for (int i = 0; i < merged.size(); i++) {
            String w = merged.get(i);
            if (w == null || w.length() < 2) continue;
            String lower = w.substring(0, 1).toLowerCase(java.util.Locale.GERMAN) + w.substring(1);
            String upper = w.substring(0, 1).toUpperCase(java.util.Locale.GERMAN) + w.substring(1);
            if (lower.equals(upper)) continue;
            boolean hasLower = merged.contains(lower) || sameSequence.contains(lower);
            boolean hasUpper = merged.contains(upper) || sameSequence.contains(upper);
            if (!hasLower || !hasUpper) continue;
            String wanted = noun ? upper : lower;
            if (w.equals(wanted)) continue;
            merged.remove(wanted);
            int k = merged.indexOf(w);
            if (k < 0) continue;
            merged.set(k, wanted);
            merged.add(k + 1, w);
            i = k + 1;
        }
    }

    private static boolean containsIgnoreCase(ArrayList<String> list, String word) {
        for (String s : list) {
            if (s != null && s.equalsIgnoreCase(word)) return true;
        }
        return false;
    }

    public boolean onSwipeT9Sequence(String digits, float[] drawing, long logId) {
		if (digits == null || digits.isEmpty() || digits.length() > 32 || shouldBeOff()
			|| isFnPanelVisible() || !InputModeKind.isPredictive(mInputMode)) return false;
        prepareSwipeT9WordStart();
        pendingSwipeLogId = -1;
        chosenSwipeLogId = -1;
        if (logId != -1 && isSwipeT9DiagnosticAllowed()) {
            pendingSwipeLogId = logId;
            chosenSwipeLogId = logId;
            correctableSwipeLogId = logId;
            pendingSwipeSequenceLength = mInputMode.getSequenceLength() + digits.length();
            // Do not launch a second getWords() request here. DataStore cancels
            // concurrent dictionary searches, which would break live suggestions.
            // The live suggestions are saved by recordSwipeT9ShownSuggestions().
        }
		// Use confirmed, local prototypes only when at least three selections agree.
		// If there is any doubt, preserve the original T9 dictionary behavior.
		String language = mLanguage == null ? null : mLanguage.getLocale().getLanguage();
		String learned = drawing == null ? null : SwipeT9Memory.match(this, language, drawing);
		if (learned != null) {
			int textCase = mInputMode.getTextCaseRaw();
			String chosen = textCase == InputMode.CASE_CAPITALIZE || textCase == InputMode.CASE_UPPER
				? new Text(mLanguage, learned).toTextCase(textCase) : learned;
			if (onText(chosen, false)) {
                if (logId != -1) {
                    ArrayList<String> learnedChoices = new ArrayList<>();
                    learnedChoices.add(chosen);
                    SwipeT9History.updateCandidates(this, logId, "shown", learnedChoices);
                    noteSwipeT9Replacement(chosen, true);
                    SwipeT9History.setChosen(this, logId, chosen, true);
                    pendingSwipeLogId = -1;
                    chosenSwipeLogId = -1;
                }
				swipedWordOpen = true;
				markSwipeT9Entered();
				return true;
			}
		}
		boolean result = false;
		feedingSwipeDigits = true;
		try {
			for (int i = 0; i < digits.length(); i++) {
				int number = digits.charAt(i) - '0';
				if (number < 2 || number > 9) return false;
				result = onNumber(number, false, 0) || result;
			}
		} finally {
			feedingSwipeDigits = false;
		}
		if (result) {
			swipedWordOpen = true;
			markSwipeT9Entered();
			if (drawing != null) rememberPendingSwipe(drawing);
		}
		return result;
	}

	/** Swipe is only active in normal predictive text fields, never in number/password modes. */
	public boolean isSwipeT9Allowed() {
		return !shouldBeOff() && !isFnPanelVisible() && (inputType == null || !inputType.isPassword()) && InputModeKind.isPredictive(mInputMode)
			&& settings.isMainLayoutNumpad() && !isTouchExplorationEnabled();
	}

	// v0.2.13: a key press right after a swiped word starts a NEW word (space in between).
	private boolean feedingSwipeDigits = false;
	private boolean swipedWordOpen = false;

	@Override
	public boolean onBackspace(int repeat) {
		swipedWordOpen = false;
		if (correctableSwipeLogId >= 0 && repeat == 0) {
			SwipeT9History.markDeleted(this, correctableSwipeLogId);
			awaitingReplacementLogId = correctableSwipeLogId;
			correctableSwipeLogId = -1;
			chosenSwipeLogId = -1;
			lastChosenSwipeLogId = -1;
		}
		return super.onBackspace(repeat);
	}

	@Override
	protected boolean onNumber(int key, boolean hold, int repeat) {
		if (InputModeKind.isPredictive(mInputMode) && DictionaryLoader.autoLoad(this, settings, mLanguage)) {
			return true;
		}
		swipeT9ClearFlash();
		if (!feedingSwipeDigits) {
			// v0.2.26: a typed key ends the old swipe; its word list must not come back later
			// (typing "Hall" + 6 showed the 5-key list "Stück, zurück ..." of an older swipe).
			swipeExtraWords = null;
			correctableSwipeLogId = -1;
			boolean startNewWord = swipedWordOpen && key >= 2 && key <= 9 && !hold;
			swipedWordOpen = false;
			if (startNewWord) {
				prepareSwipeT9WordStart();
			}
		}
		return super.onNumber(key, hold, repeat);
	}


	@Override
	protected TraditionalT9 getFinalContext() {
		return this;
	}


	private void runHeavyInitTasks() {
		LanguageCollection.init(getApplicationContext());
		DataStore.init(getApplicationContext());
		mindReader.init(getApplicationContext()); // create the database tables, if they don't exist already
		Logger.d(LOG_TAG, "Heavy initialization tasks completed successfully");
	}


	private void runBackgroundTasks() {
		SupremeExecutor.submit(() -> {
			mindReader.persist();
			voiceInputOps.forceAlternativeInput(false).enableOfflineMode();
			if (!DictionaryLoader.isRunning()) {
				DataStore.saveWordPairs();
				DataStore.normalizeNext();
			}
		});
	}
}
