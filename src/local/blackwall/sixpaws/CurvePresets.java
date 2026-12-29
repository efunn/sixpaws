package local.blackwall.sixpaws;

import android.content.SharedPreferences;

import java.util.ArrayList;
import java.util.List;

/**
 * The curves in use and the presets, kept on the phone between runs. There's no
 * saving step: changing a preset starts a new one at the top of the list, which
 * takes further changes until another preset is picked. Finished presets are
 * never changed, only deleted.
 */
public final class CurvePresets {
    private static final String KEY_CURRENT = "current";
    private static final String KEY_DRAFT = "unsaved";
    private static final String KEY_SAVED = "saved";

    private final SharedPreferences prefs;
    private String current;
    /** The preset still taking changes, or null. */
    private String draft;
    /** Newest first. */
    private final List<String> saved = new ArrayList<>();

    public CurvePresets(SharedPreferences prefs) {
        this.prefs = prefs;
        for (String text : prefs.getString(KEY_SAVED, "").split("\n")) {
            // Also drops copies that were started but never changed.
            if (Curves.decode(text) != null && !saved.contains(text)) {
                saved.add(text);
            }
        }
        draft = prefs.getString(KEY_DRAFT, null);
        if (Curves.decode(draft) == null || saved.contains(draft)) {
            draft = null;
        }
        current = prefs.getString(KEY_CURRENT, Curves.STRAIGHT);
        if (!list().contains(current)) {
            current = Curves.STRAIGHT;
        }
    }

    /** Newest first, with straight lines at the end. */
    public List<String> list() {
        List<String> all = new ArrayList<>();
        if (draft != null) {
            all.add(draft);
        }
        all.addAll(saved);
        all.add(Curves.STRAIGHT);
        return all;
    }

    public String current() {
        return current;
    }

    public boolean canDelete(String preset) {
        return preset.equals(draft) || saved.contains(preset);
    }

    public void pick(String preset) {
        if (preset.equals(current)) {
            return;
        }
        finishDraft();
        current = preset;
        store();
    }

    /** Keeps the draft as it is, so the next change starts a new one. Leaves
     * list() the same, as the draft was already at the top. */
    public void finishDraft() {
        if (draft != null) {
            saved.add(0, draft);
            draft = null;
        }
    }

    /** Whether the next change would go into the preset in use, rather than
     * already starting a new one. */
    public boolean canStartNew() {
        return current.equals(draft) && !saved.contains(draft);
    }

    /** Keeps the preset in use as it is and puts a copy of it at the top, which
     * takes the next changes. */
    public void startNew() {
        if (canStartNew()) {
            saved.add(0, draft);
            store();
        }
    }

    public void edited(String curves) {
        if (curves.equals(current)) {
            return;
        }
        if (!current.equals(draft)) {
            finishDraft();
        }
        current = curves;
        boolean exists = saved.contains(curves) || curves.equals(Curves.STRAIGHT);
        draft = exists ? null : curves;
        store();
    }

    /** Deleting the one in use moves on to the one after it. */
    public void delete(String preset) {
        int index = list().indexOf(preset);
        if (preset.equals(draft)) {
            draft = null;
        } else {
            saved.remove(preset);
        }
        if (preset.equals(current)) {
            current = list().get(index);
        }
        store();
    }

    private void store() {
        prefs.edit()
                .putString(KEY_CURRENT, current)
                .putString(KEY_DRAFT, draft)
                .putString(KEY_SAVED, String.join("\n", saved))
                .apply();
    }
}
