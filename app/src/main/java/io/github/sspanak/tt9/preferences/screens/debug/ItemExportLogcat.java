package io.github.sspanak.tt9.preferences.screens.debug;

import androidx.preference.Preference;

import io.github.sspanak.tt9.db.customWords.LogcatExporter;
import io.github.sspanak.tt9.preferences.PreferencesActivity;
import io.github.sspanak.tt9.preferences.items.ItemExportAbstract;
import io.github.sspanak.tt9.ui.notifications.DictionaryProgressNotification;

public class ItemExportLogcat extends ItemExportAbstract {
	public static final String NAME = "pref_export_logcat";

	public ItemExportLogcat(Preference item, PreferencesActivity activity) {
		super(item, activity, null, null);
	}

	@Override
	protected LogcatExporter getProcessor() {
		return LogcatExporter.getInstance();
	}

	@Override
	protected boolean onStartProcessing() {
		return getProcessor().setIncludeSystemLogs(activity.getSettings().getEnableSystemLogs()).run(activity);
	}

	/** Swipe-T9 v0.2.28: tell where the file is and offer to share it. */
	private void showShareDialog(String outputFile) {
		final android.net.Uri uri = io.github.sspanak.tt9.db.customWords.AbstractExporter.getLastExportUri();
		final String name = outputFile.replace(java.io.File.pathSeparator, "/").replace("Documents/", "Dokumente/");
		android.app.AlertDialog.Builder b = new android.app.AlertDialog.Builder(activity)
			.setTitle("Protokoll gespeichert")
			.setMessage("Die Textdatei liegt im Ordner:\n" + name)
			.setNegativeButton("OK", null);
		if (uri != null) {
			b.setPositiveButton("Teilen", (d, w) -> {
				android.content.Intent send = new android.content.Intent(android.content.Intent.ACTION_SEND)
					.setType("text/plain")
					.putExtra(android.content.Intent.EXTRA_STREAM, uri)
					.addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION);
				activity.startActivity(android.content.Intent.createChooser(send, "Protokoll teilen"));
			});
		}
		b.show();
	}


	@Override
	protected void onFinishProcessing(String outputFile) {
		activity.runOnUiThread(() -> {
			DictionaryProgressNotification.getInstance(activity).hide();
			setAndNotifyReady();

			if (outputFile == null) {
				item.setSummary("Export failed");
			} else {
				item.setSummary("Gespeichert: " + outputFile);
				showShareDialog(outputFile);
			}
		});
	}
}
