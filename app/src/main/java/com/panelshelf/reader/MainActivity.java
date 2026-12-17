package com.panelshelf.reader;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.*;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.*;
import android.graphics.drawable.*;
import android.net.Uri;
import android.os.*;
import android.provider.DocumentsContract;
import android.text.TextUtils;
import android.util.LruCache;
import android.view.*;
import android.widget.*;
import org.json.JSONObject;

import java.util.*;
import java.util.concurrent.*;

public final class MainActivity extends Activity {
    private static final int PICK_FOLDER = 41;
    private static final int PICK_FILES = 42;
    private static final int CHANGE_FOLDER = 43;
    private static final int EXPORT_BACKUP = 44, IMPORT_BACKUP = 45;
    private static final int MATCH = -1, WRAP = -2;
    private static final String STORAGE = "com.android.externalstorage.documents";

    private final ExecutorService scanWorker = Executors.newSingleThreadExecutor();
    private final ExecutorService coverWorker = Executors.newFixedThreadPool(2);
    private final ExecutorService readerWorker = Executors.newSingleThreadExecutor();
    private final LruCache<String, Bitmap> covers = new LruCache<>(30 * 1024 * 1024) {
        @Override protected int sizeOf(String key, Bitmap bitmap) { return bitmap.getAllocationByteCount(); }
    };
    private final Set<String> pendingCovers = new HashSet<>();
    private final Set<String> failedCovers = new HashSet<>();
    private LibraryStore store;
    private ReadingData reading;
    private View nextVolumeButton;
    private String openedReadingKey;
    private LibraryStore.Library active;
    private List<LibraryStore.Comic> comics = List.of();
    private LinearLayout root;
    private CoverFlow flow;
    private final LruCache<String, LibraryStore.Shelf> shelfCache = new LruCache<>(6);
    private ListView shelfList;
    private ComicRows comicRows;
    private int gridColumns;
    private int shownSelection = -1;
    private float rotatedHeaderFraction;
    private float rotatedRowFraction = -1;
    private ExpandableTitle comicTitle;
    private TextView comicPosition;
    private FavoriteButton selectedFavorite;
    private AppLock appLock;
    private Dialog lockScreen;
    private Dialog settingsScreen;
    private boolean appVisible;
    private final ArrayDeque<Runnable> pendingUnlockedActions = new ArrayDeque<>();
    private ReaderView reader;
    private View readerControls;
    private TextView pageBadge;
    private int totalPages;
    private Future<?> scanning, opening;
    private long scanToken, readerToken, coverGeneration;
    private boolean isOpening, dark, amoled;
    private int background, text, muted, accent, onAccent;
    private boolean editingExisting;
    private String draftName = "", draftPath = "";
    private Uri draftFolder;
    private String pickerLibraryId;
    private int pickerRequest;
    private AlertDialog folderDialog;
    private EditText folderNameInput, folderPathInput;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        appLock = new AppLock(this);
        try {
            store = new LibraryStore(this);
            reading = new ReadingData(store.prefs);
        } catch (Exception error) {
            dark = true;
            palette();
            newRoot();
            centerMessage(root, "Couldn’t open Comic Manager", "The library index could not be read.");
            return;
        }
        if (state != null) {
            editingExisting = state.getBoolean("existing");
            draftName = state.getString("name", "");
            draftPath = state.getString("path", "");
            String folder = state.getString("folder");
            draftFolder = folder == null ? null : Uri.parse(folder);
            pickerLibraryId = state.getString("pickerLibrary");
            pickerRequest = state.getInt("pickerRequest");
        }
        active = byId(store.prefs.getString("library", ""));
        if (active == null && !store.libraries.isEmpty()) active = store.libraries.get(0);
        dark = darkForTheme(getResources().getConfiguration());
        palette();
        showHome();
        if (pickerRequest == 0 && state != null && state.getBoolean("folderDialog")) {
            whenUnlocked(this::showFolderForm);
        }
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        preserveDraft();
        state.putBoolean("folderDialog", folderDialog != null && folderDialog.isShowing());
        state.putBoolean("existing", editingExisting);
        state.putString("name", draftName);
        state.putString("path", draftPath);
        state.putString("folder", draftFolder == null ? null : draftFolder.toString());
        state.putString("pickerLibrary", pickerLibraryId);
        state.putInt("pickerRequest", pickerRequest);
    }

    private int themeChoice() {
        return store.prefs.getInt("theme", store.prefs.getBoolean("dark", true) ? 2 : 1);
    }

    private boolean darkForTheme(Configuration configuration) {
        return switch (themeChoice()) {
            case 1 -> false;
            case 2, 3 -> true;
            default -> (configuration.uiMode & Configuration.UI_MODE_NIGHT_MASK)
                    == Configuration.UI_MODE_NIGHT_YES;
        };
    }

    private void palette() {
        amoled = store != null && themeChoice() == 3;
        background = amoled ? Color.BLACK : dark ? 0xff0c1019 : 0xffeef2fb;
        text = dark ? 0xfff0f4ff : 0xff172137;
        muted = dark ? 0xffaebbd1 : 0xff4c5d79;
        accent = dark ? 0xffa6c7ff : 0xff2053a4;
        onAccent = dark ? 0xff102039 : Color.WHITE;
    }
    private void systemBars() {
        Window window = getWindow();
        WindowManager.LayoutParams attributes = window.getAttributes();
        attributes.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        window.setAttributes(attributes);
        window.setDecorFitsSystemWindows(false);
        View decor = window.getDecorView();
        if (decor.isAttachedToWindow()) hideSystemBars(decor);
        else decor.post(() -> hideSystemBars(decor));
    }

    private void hideSystemBars(View decor) {
        WindowInsetsController controller = decor.getWindowInsetsController();
        if (controller == null) return;
        controller.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        controller.hide(WindowInsets.Type.systemBars());
    }

    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (focused) hideSystemBars(getWindow().getDecorView());
    }

    private void setShelfContent(View content) {
        FrameLayout backdrop = new FrameLayout(this);
        if (amoled) backdrop.setBackgroundColor(Color.BLACK);
        else backdrop.setBackground(GlassSurface.backdrop(dark));
        backdrop.addView(content, new FrameLayout.LayoutParams(MATCH, MATCH));
        backdrop.setOnApplyWindowInsetsListener((view, insets) -> {
            Insets cutout = insets.getInsetsIgnoringVisibility(WindowInsets.Type.displayCutout());
            backdrop.setPadding(cutout.left, cutout.top, cutout.right, cutout.bottom);
            return insets;
        });
        setContentView(backdrop);
    }
    private void newRoot() {
        systemBars();
        root = column();

        root.setPadding(dp(22), dp(10), dp(22), dp(15));
        setShelfContent(root);
        flow = null;
        shownSelection = -1;
    }

    private LinearLayout line() {
        LinearLayout line = new LinearLayout(this);
        line.setGravity(Gravity.CENTER_VERTICAL);
        return line;
    }

    private LinearLayout column() {
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        return column;
    }

    private TextView label(CharSequence value, float size, int color, boolean bold) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(color);
        view.setIncludeFontPadding(false);
        view.setTypeface(Typeface.create(bold ? "sans-serif-medium" : "sans-serif", Typeface.NORMAL));
        return view;
    }

    private GradientDrawable shape(int color, int stroke, int radius) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(color);
        drawable.setCornerRadius(dp(radius));
        if (stroke != 0) drawable.setStroke(dp(1), stroke);
        return drawable;
    }

    private Drawable glass(int radius, boolean raised) {
        int fill = amoled ? (raised ? 0xff12151d : 0xff0c1018)
                : dark ? (raised ? 0xff1b263b : 0xff141e30)
                : raised ? 0xfffafbff : 0xffe2ebfa;
        return shape(fill, dark ? 0xff324661 : 0xffb8c9e5, radius);
    }

    private RippleDrawable glassRipple(int radius, boolean primary) {
        Drawable fill = primary
                ? shape(dark ? 0xffa6c7ff : 0xff2456a8, 0, radius)
                : glass(radius, false);
        return new RippleDrawable(ColorStateList.valueOf(dark ? 0x447799cb : 0x28425d91),
                fill, shape(Color.WHITE, 0, radius));
    }

    private final class ExpandableTitle extends LinearLayout {
        private final TextView title;
        private final ImageButton expand;
        private final int lines;
        private String fullTitle = "";
        private boolean expanded;

        ExpandableTitle(int size, int color, int lines) {
            super(MainActivity.this);
            this.lines = lines;
            setGravity(Gravity.CENTER_VERTICAL);
            title = label("", size, color, true);
            title.setMaxLines(lines);
            title.setEllipsize(TextUtils.TruncateAt.END);
            addView(title, new LinearLayout.LayoutParams(0, WRAP, 1));
            expand = iconButton(R.drawable.ic_chevron_down, "Expand title", this::toggleExpanded);
            expand.setFocusable(false);
            expand.setVisibility(GONE);
            addView(expand, new LinearLayout.LayoutParams(dp(48), dp(48)));
        }

        void setText(String value) {
            if (fullTitle.equals(value)) return;
            fullTitle = value;
            title.setText(value);
            if (expanded) toggleExpanded();
        }

        private void toggleExpanded() {
            expanded = !expanded;
            title.setMaxLines(expanded ? Integer.MAX_VALUE : lines);
            title.setEllipsize(expanded ? null : TextUtils.TruncateAt.END);
            expand.setContentDescription(expanded ? "Collapse title" : "Expand title");
            expand.setRotation(expanded ? 180f : 0f);
        }

        @Override protected void onMeasure(int widthSpec, int heightSpec) {
            int width = MeasureSpec.getSize(widthSpec) - getPaddingLeft() - getPaddingRight();
            boolean overflow = false;
            if (!fullTitle.isEmpty() && width > 0) {
                android.text.StaticLayout layout = android.text.StaticLayout.Builder.obtain(
                        fullTitle, 0, fullTitle.length(), title.getPaint(), width)
                        .setMaxLines(lines).setEllipsize(TextUtils.TruncateAt.END).build();
                overflow = layout.getLineCount() > 0 &&
                        layout.getEllipsisCount(layout.getLineCount() - 1) > 0;
            }
            int visibility = expanded || overflow ? VISIBLE : GONE;
            if (expand.getVisibility() != visibility) expand.setVisibility(visibility);
            super.onMeasure(widthSpec, heightSpec);
        }
    }

    private int signalColor() {
        return dark ? 0xffffa5b2 : 0xff9e2944;
    }

    private ImageButton iconButton(int resource, String description, Runnable action) {
        ImageButton icon = new ImageButton(this);
        icon.setImageResource(resource);
        icon.setImageTintList(ColorStateList.valueOf(accent));
        icon.setScaleType(ImageView.ScaleType.CENTER);
        icon.setBackground(glassRipple(24, false));
        icon.setPadding(0, 0, 0, 0);
        icon.setContentDescription(description);
        icon.setOnClickListener(view -> action.run());
        return icon;
    }
    private TextView button(String value, boolean primary, Runnable action) {
        TextView view = label(value, 14, primary ? onAccent : text, true);
        view.setGravity(Gravity.CENTER);
        view.setMinHeight(dp(48));
        view.setPadding(dp(14), dp(8), dp(14), dp(8));
        view.setBackground(glassRipple(primary ? 26 : 24, primary));
        view.setOnClickListener(v -> action.run());
        view.setFocusable(true);
        view.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override public void onInitializeAccessibilityNodeInfo(View host,
                    android.view.accessibility.AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.setClassName("android.widget.Button");
            }
        });
        return view;
    }

    private void gap(LinearLayout parent, int height) {
        parent.addView(new View(this), new LinearLayout.LayoutParams(MATCH, dp(height)));
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private void showHome() {
        if (active == null) {
            cancelScan();
            comics = List.of();
            if (!store.prefs.getBoolean("welcomed", false)) showWelcome();
            else showShelf(false, false);
        } else {
            showCachedShelf();
        }
    }

    private void showWelcome() {
        systemBars();
        flow = null;
        shownSelection = -1;
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);

        LinearLayout page = column();
        page.setGravity(Gravity.CENTER);
        page.setPadding(dp(26), dp(35), dp(26), dp(35));
        scroll.addView(page, new ScrollView.LayoutParams(MATCH, WRAP));
        LinearLayout content = column();
        content.setGravity(Gravity.START);
        content.setPadding(dp(26), dp(26), dp(26), dp(24));
        content.setBackground(glass(36, true));
        int available = getResources().getDisplayMetrics().widthPixels - dp(52);
        page.addView(content, new LinearLayout.LayoutParams(Math.min(dp(460), available), WRAP));

        ImageView icon = new ImageView(this);
        icon.setImageResource(R.drawable.ic_panelshelf);
        content.addView(icon, new LinearLayout.LayoutParams(dp(98), dp(98)));
        gap(content, 25);
        TextView brand = label("Comic Manager", 42, text, true);
        brand.setTypeface(Typeface.create("sans-serif-black", Typeface.NORMAL));
        brand.setLetterSpacing(-.045f);
        brand.setGravity(Gravity.START);
        content.addView(brand);
        gap(content, 10);
        TextView tagline = label("Your comics, offline", 23, accent, true);
        tagline.setGravity(Gravity.START);
        content.addView(tagline);
        gap(content, 15);
        TextView description = label("Choose a folder to browse your covers and read your comics in one app. Your files stay on your device.", 16, muted, false);
        description.setGravity(Gravity.START);
        description.setLineSpacing(dp(4), 1f);
        content.addView(description);
        gap(content, 27);
        content.addView(button("Create your first library", true, () -> beginFolder(false)), new LinearLayout.LayoutParams(MATCH, WRAP));
        gap(content, 10);
        content.addView(button("Add an existing library", false, () -> beginFolder(true)), new LinearLayout.LayoutParams(MATCH, WRAP));
        gap(content, 10);
        content.addView(button("Restore a backup", false, () -> pickBackup(false)), new LinearLayout.LayoutParams(MATCH, WRAP));
        setShelfContent(scroll);
        content.setAlpha(0f);
        content.setTranslationY(dp(12));
        content.animate().alpha(1).translationY(0).setDuration(280).start();
    }

    @Override public void onConfigurationChanged(Configuration configuration) {
        super.onConfigurationChanged(configuration);
        if (store == null) return;
        boolean themeChanged = dark != darkForTheme(configuration);
        if (themeChanged) {
            dark = darkForTheme(configuration);
            palette();
        }
        if (themeChanged && reader == null && !isOpening &&
                (shelfList == null || !shelfList.isAttachedToWindow())) {
            showHome();
            return;
        }
        if (shelfList == null || !shelfList.isAttachedToWindow()) return;
        rememberShelfPosition();
        if (active != null) {
            active.coverPosition = Math.round(active.coverPosition);
            if (gridColumns > 0 && active.listPosition > 0) {
                active.listPosition = 1 + (active.listPosition - 1) * gridColumns / gridColumnCount();
            } else if (active.listPosition == 0 && active.listTop < 0 && root.getHeight() > 0) {
                View firstComic = shelfList.getChildAt(1);
                if (firstComic instanceof ComicRow && shelfList.getHeight() > 0) {
                    active.listPosition = 1;
                    rotatedRowFraction = Math.max(0f, Math.min(.8f,
                            firstComic.getTop() / (float) shelfList.getHeight()));
                } else {
                    rotatedHeaderFraction = -active.listTop / (float) root.getHeight();
                }
            }
        }
        LibraryStore.Shelf cached = active == null ? null : shelfCache.get(active.id);
        showShelf(scanning != null && !scanning.isDone(), cached != null && cached.unavailable());
    }

    private boolean landscapeShelf() {
        return getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE
                && getResources().getConfiguration().screenWidthDp >= 520;
    }

    private int gridColumnCount() {
        return Math.max(2, (getResources().getConfiguration().screenWidthDp - 44) / 155);
    }

    private void showShelf(boolean loading, boolean unavailable) {
        systemBars();
        flow = null;
        shownSelection = -1;
        shelfList = new ListView(this);
        shelfList.setDivider(null);
        shelfList.setDividerHeight(0);
        shelfList.setClipToPadding(false);
        shelfList.setPadding(0, 0, 0, dp(16));
        shelfList.setSelector(new ColorDrawable(Color.TRANSPARENT));
        setShelfContent(shelfList);


        root = column();
        boolean landscape = landscapeShelf();
        boolean grid = store.prefs.getBoolean("libraryGrid", false);
        gridColumns = grid ? gridColumnCount() : 0;
        root.setPadding(dp(22), dp(10), dp(22), 0);
        LinearLayout heading = line();
        ImageView mark = new ImageView(this);
        mark.setImageResource(R.drawable.ic_panelshelf);
        mark.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        LinearLayout.LayoutParams markSlot = new LinearLayout.LayoutParams(dp(32), dp(32));
        markSlot.setMarginEnd(dp(8));
        heading.addView(mark, markSlot);
        TextView wordmark = label("Comic Manager", 18, text, true);
        wordmark.setMaxLines(2);
        wordmark.setEllipsize(TextUtils.TruncateAt.END);
        heading.addView(wordmark, new LinearLayout.LayoutParams(0, WRAP, 1));
        heading.addView(compactHomeAction(R.drawable.ic_search, "Search libraries", this::searchLibraries),
                new LinearLayout.LayoutParams(dp(48), dp(48)));
        if (active != null) {
            heading.addView(compactHomeAction(R.drawable.ic_manage_library, "Manage library", this::manageLibrary),
                    new LinearLayout.LayoutParams(dp(48), dp(48)));
        }
        heading.addView(compactHomeAction(R.drawable.ic_settings_gear, "Settings", this::settings),
                new LinearLayout.LayoutParams(dp(48), dp(48)));
        root.addView(heading, new LinearLayout.LayoutParams(MATCH, WRAP));
        gap(root, 6);

        LinearLayout librarySummary = column();
        root.addView(librarySummary, new LinearLayout.LayoutParams(MATCH, WRAP));
        librarySummary.addView(libraryPill(), new LinearLayout.LayoutParams(WRAP, dp(48)));
        if (active != null) {
            String count = loading ? "Scanning storage…" : comics.size() + (comics.size() == 1 ? " comic" : " comics");
            TextView libraryCount = label(count, 13, muted, false);
            libraryCount.setPadding(dp(12), dp(4), 0, 0);
            librarySummary.addView(libraryCount, new LinearLayout.LayoutParams(MATCH, WRAP));
        }

        gap(root, 8);
        if (comics.isEmpty()) {
            showEmpty(loading, unavailable);
        } else {
            if (!grid) {
                showCarousel(comics, landscape);
                continueShelf(root);
                gap(root, landscape ? 16 : 26);
            }
            root.addView(label("Comic files", 22, text, true));
            gap(root, 8);
        }
        shelfList.addHeaderView(root, null, false);
        if (gridColumns > 0 && !comics.isEmpty()) {
            LinearLayout footer = column();
            footer.setPadding(dp(22), 0, dp(22), 0);
            continueShelf(footer);
            if (footer.getChildCount() > 0) shelfList.addFooterView(footer, null, false);
        }
        comicRows = new ComicRows(comics, gridColumns);
        shelfList.setAdapter(comicRows);
        shelfList.setOnDragListener(new ComicOrderDrag(shelfList, comicRows));
        if (!loading && active != null && !comics.isEmpty() &&
                (active.listPosition > 0 || active.listTop < 0)) {
            int position = Math.min(active.listPosition, comicRows.getCount());
            if (rotatedRowFraction >= 0) {
                float fraction = rotatedRowFraction;
                rotatedRowFraction = -1;
                ListView list = shelfList;
                list.post(() -> list.setSelectionFromTop(position, Math.round(fraction * list.getHeight())));
            } else if (position == 0 && rotatedHeaderFraction > 0) {
                float fraction = rotatedHeaderFraction;
                rotatedHeaderFraction = 0;
                ListView list = shelfList;
                View header = root;
                list.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
                    @Override public void onLayoutChange(View view, int l, int t, int r, int b,
                            int oldL, int oldT, int oldR, int oldB) {
                        list.removeOnLayoutChangeListener(this);
                        list.post(() -> list.scrollListBy(Math.round(fraction * header.getHeight())));
                    }
                });
            } else {
                shelfList.setSelectionFromTop(position, active.listTop);
            }
        }
        shelfList.setOnItemClickListener((parent, view, position, id) -> {
            int index = position - shelfList.getHeaderViewsCount();
            if (gridColumns == 0 && index >= 0 && index < comics.size()) openShelfComic(index);
        });
    }

    private ImageButton compactHomeAction(int icon, String description, Runnable action) {
        ImageButton button = iconButton(icon, description, action);
        button.setBackground(new android.graphics.drawable.InsetDrawable(glassRipple(18, false), dp(6)));
        button.setPadding(0, 0, 0, 0);
        return button;
    }

    private final class FavoriteButton extends ImageButton {
        private LibraryStore.Comic comic;

        FavoriteButton() {
            super(MainActivity.this);
            setImageResource(R.drawable.ic_favorite);
            setScaleType(ImageView.ScaleType.CENTER);
            setBackground(new InsetDrawable(new RippleDrawable(ColorStateList.valueOf(0x55ffffff),
                    shape(0xff162238, 0xff71839f, 20), null), dp(5)));
            setPadding(0, 0, 0, 0);
            setOnClickListener(view -> {
                reading.toggleFavorite(LibraryStore.key(comic.uri()));
                refresh();
                if (flow == null) return;
                selectedFavorite.refresh();
                for (int i = 0; i < shelfList.getChildCount(); i++) {
                    if (shelfList.getChildAt(i) instanceof ComicRow row) row.favorite.refresh();
                }
            });
        }

        void bind(LibraryStore.Comic value) {
            comic = value;
            refresh();
        }

        void refresh() {
            if (comic == null) return;
            boolean favorite = reading.favorite(LibraryStore.key(comic.uri()));
            setImageResource(favorite ? R.drawable.ic_favorite_red : R.drawable.ic_favorite);
            setContentDescription((favorite ? "Unfavorite " : "Favorite ") + comic.title());
            setStateDescription(favorite ? "Favorited" : "Not favorited");
        }
    }

    private View libraryPill() {
        LinearLayout pill = line();
        pill.setPadding(dp(12), 0, dp(12), 0);
        pill.setBackground(glassRipple(32, false));
        TextView name = label(active == null ? "Your libraries" : active.name, 16, text, true);
        name.setMaxLines(1);
        name.setEllipsize(TextUtils.TruncateAt.END);
        pill.addView(name, new LinearLayout.LayoutParams(WRAP, WRAP, 1));
        TextView indicator = label(store.libraries.size() > 1 ? "↕" : "⌄", 20, accent, true);
        LinearLayout.LayoutParams indicatorParams = new LinearLayout.LayoutParams(WRAP, WRAP);
        indicatorParams.leftMargin = dp(8);
        pill.addView(indicator, indicatorParams);
        pill.setContentDescription(name.getText() + ", switch libraries");
        pill.setFocusable(true);
        pill.setOnClickListener(view -> libraryMenu());
        if (store.libraries.size() > 1) {
            pill.setOnTouchListener(new View.OnTouchListener() {
                private float downY;

                @Override public boolean onTouch(View view, MotionEvent event) {
                    switch (event.getActionMasked()) {
                        case MotionEvent.ACTION_DOWN:
                            downY = event.getRawY();
                            view.getParent().requestDisallowInterceptTouchEvent(true);
                           break;
                        case MotionEvent.ACTION_UP:
                            float distance = event.getRawY() - downY;
                            view.getParent().requestDisallowInterceptTouchEvent(false);
                            if (Math.abs(distance) >= dp(28)) {
                                view.setPressed(false);
                                stepLibrary(distance < 0 ? 1 : -1);
                                return true;
                            }
                            break;
                        case MotionEvent.ACTION_CANCEL:
                            view.getParent().requestDisallowInterceptTouchEvent(false);
                            break;
                        default:
                            break;
                    }
                    return false;
                }
            });
        }
        return pill;
    }

    private void stepLibrary(int direction) {
        int index = store.libraries.indexOf(active);
        if (index < 0) return;
        int next = Math.floorMod(index + direction, store.libraries.size());
        if (next != index) selectLibrary(store.libraries.get(next));
    }

    private void openShelfComic(int index) {
        rememberShelfPosition();
        active.coverPosition = index;
        openComic(comics.get(index));
    }

    private void rememberShelfPosition() {
        if (active == null || shelfList == null || comics.isEmpty()) return;
        View first = shelfList.getChildAt(0);
        if (first != null) {
            active.listPosition = shelfList.getFirstVisiblePosition();
            active.listTop = first.getTop() - shelfList.getPaddingTop();
        }
    }

    private final class ComicRows extends BaseAdapter {
        private final List<LibraryStore.Comic> entries;
        private final int columns;
        private List<LibraryStore.Comic> preview;

        ComicRows(List<LibraryStore.Comic> entries, int columns) {
            this.entries = entries;
            this.columns = columns;
        }
        @Override public int getCount() {
            return columns == 0 ? entries.size() : (entries.size() + columns - 1) / columns;
        }
        @Override public LibraryStore.Comic getItem(int position) {
            return displayed().get(position * Math.max(1, columns));
        }
        @Override public long getItemId(int position) { return position; }

        private List<LibraryStore.Comic> displayed() {
            return preview == null ? entries : preview;
        }

        @Override public View getView(int position, View recycled, android.view.ViewGroup parent) {
            if (columns > 0) {
                ComicGridRow row = recycled instanceof ComicGridRow existing
                        ? existing : new ComicGridRow(columns);
                row.bind(displayed(), position * columns);
                return row;
            }
            ComicRow row = recycled instanceof ComicRow existing ? existing : new ComicRow();
            row.bind(getItem(position), position);
            return row;
        }
    }

    private final class ComicGridRow extends LinearLayout {
        private final int columns;

        ComicGridRow(int columns) {
            super(MainActivity.this);
            this.columns = columns;
            setPadding(dp(22), dp(5), dp(22), dp(5));
            setBaselineAligned(false);
            for (int col = 0; col < columns; col++) {
                LinearLayout card = column();
                card.setPadding(dp(8), dp(8), dp(8), dp(8));
                card.setBackground(glassRipple(18, false));
                ImageView cover = new ImageView(MainActivity.this);
                cover.setScaleType(ImageView.ScaleType.FIT_CENTER);
                cover.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
                FrameLayout art = new FrameLayout(MainActivity.this);
                art.addView(cover, new FrameLayout.LayoutParams(MATCH, MATCH));
                art.addView(new FavoriteButton(), new FrameLayout.LayoutParams(dp(48), dp(48),
                        Gravity.TOP | Gravity.END));
                card.addView(art, new LayoutParams(MATCH, dp(150)));
                gap(card, 8);
                TextView title = label("", 14, text, true);
                title.setLines(2);
                title.setEllipsize(TextUtils.TruncateAt.END);
                card.addView(title, new LayoutParams(MATCH, WRAP));
                LayoutParams params = new LayoutParams(0, WRAP, 1);
                if (col > 0) params.setMarginStart(dp(10));
                addView(card, params);
            }
        }

        void bind(List<LibraryStore.Comic> entries, int start) {
            for (int col = 0; col < columns; col++) {
                LinearLayout card = (LinearLayout) getChildAt(col);
                int index = start + col;
                boolean visible = index < entries.size();
                card.setVisibility(visible ? VISIBLE : INVISIBLE);
                if (!visible) continue;
                LibraryStore.Comic comic = entries.get(index);
                card.setTag(comic);
                FrameLayout art = (FrameLayout) card.getChildAt(0);
                ImageView cover = (ImageView) art.getChildAt(0);
                bindCover(cover, comic);
                ((FavoriteButton) art.getChildAt(1)).bind(comic);
                ((TextView) card.getChildAt(card.getChildCount() - 1)).setText(comic.title());
                card.setOnClickListener(view -> openShelfComic(index));
                card.setOnLongClickListener(view -> startComicDrag(view, index));
            }
            refreshCovers();
        }

        void refreshCovers() {
            for (int col = 0; col < columns; col++) {
                LinearLayout card = (LinearLayout) getChildAt(col);
                if (card.getVisibility() != VISIBLE) continue;
                FrameLayout art = (FrameLayout) card.getChildAt(0);
                ImageView cover = (ImageView) art.getChildAt(0);
                refreshThumbnail(cover, (LibraryStore.Comic) cover.getTag());
            }
        }

        @Override protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            refreshCovers();
        }
    }

    private final class ComicRow extends LinearLayout {
        private final ExpandableTitle title;
        private final TextView format;
        private final ImageView thumbnail;
        private final FavoriteButton favorite;
        private LibraryStore.Comic boundComic;

        ComicRow() {
            super(MainActivity.this);
            setGravity(Gravity.CENTER_VERTICAL);
            setMinimumHeight(dp(72));
            setPadding(dp(22), dp(8), dp(22), dp(8));

            LinearLayout card = line();
            card.setPadding(dp(14), dp(10), dp(10), dp(10));
            card.setBackground(glassRipple(22, false));
            card.setOnClickListener(view -> openShelfComic((int) getTag()));
            card.setOnLongClickListener(view -> startComicDrag(view, (int) getTag()));
            addView(card, new LinearLayout.LayoutParams(MATCH, WRAP));
            thumbnail = new ImageView(MainActivity.this);
            thumbnail.setScaleType(ImageView.ScaleType.FIT_CENTER);
            thumbnail.setBackground(shape(amoled ? Color.BLACK : dark ? 0xff172828 : 0xffdeded4, 0, 6));
            thumbnail.setClipToOutline(true);
            thumbnail.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            LinearLayout.LayoutParams cover = new LinearLayout.LayoutParams(dp(44), dp(62));
            cover.rightMargin = dp(12);
            card.addView(thumbnail, cover);
            LinearLayout labels = column();
            title = new ExpandableTitle(16, text, 2);
            labels.addView(title, new LinearLayout.LayoutParams(MATCH, WRAP));
            gap(labels, 5);
            format = label("", 12, muted, false);
            labels.addView(format);
            card.addView(labels, new LinearLayout.LayoutParams(0, WRAP, 1));
            favorite = new FavoriteButton();
            card.addView(favorite, new LinearLayout.LayoutParams(dp(48), dp(48)));
        }

        void bind(LibraryStore.Comic comic, int index) {
            setTag(index);
            boundComic = comic;
            bindCover(thumbnail, comic);
            title.setText(comic.title());
            format.setText(comic.images().isEmpty() ? comic.format().toUpperCase(Locale.ROOT) : "Image folder");
            favorite.bind(comic);
        }

        void refreshCover() {
            refreshThumbnail(thumbnail, boundComic);
        }

        @Override protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            refreshCover();
        }
    }

    private void bindCover(ImageView view, LibraryStore.Comic comic) {
        if (!comic.equals(view.getTag())) {
            view.setTag(comic);
            view.setImageResource(R.drawable.ic_panelshelf);
            view.setImageAlpha(95);
        }
        refreshThumbnail(view, comic);
    }

    private void refreshThumbnail(ImageView view, LibraryStore.Comic comic) {
        if (comic == null || view.getImageAlpha() == 255) return;
        Bitmap cover = getCover(comic);
        if (cover != null && (!(view.getDrawable() instanceof BitmapDrawable drawable) ||
                drawable.getBitmap() != cover)) {
            view.setImageBitmap(cover);
            view.setImageAlpha(255);
        }
    }

    private void refreshVisibleThumbnails() {
        if (shelfList == null) return;
        for (int i = 0; i < shelfList.getChildCount(); i++) {
            if (shelfList.getChildAt(i) instanceof ComicRow row) row.refreshCover();
            if (shelfList.getChildAt(i) instanceof ComicGridRow row) row.refreshCovers();
        }
    }

    private boolean startComicDrag(View card, int index) {
        return comics.size() > 1 && card.startDragAndDrop(null, new View.DragShadowBuilder(card),
                comics.get(index), 0);
    }

    private final class ComicOrderDrag implements View.OnDragListener {
        private final ListView list;
        private final ComicRows rows;
        private int scrollStep;
        private float dragX, dragY;
        private LibraryStore.Comic dragging;
        private final Runnable scroll = new Runnable() {
            @Override public void run() {
                if (scrollStep == 0 || !list.isAttachedToWindow()) return;
                list.scrollListBy(scrollStep);
                previewAt(dragX, dragY);
                list.postOnAnimation(this);
            }
        };

        ComicOrderDrag(ListView list, ComicRows rows) {
            this.list = list;
            this.rows = rows;
        }

        @Override public boolean onDrag(View view, DragEvent event) {
            if (!(event.getLocalState() instanceof LibraryStore.Comic comic)) return false;
            switch (event.getAction()) {
                case DragEvent.ACTION_DRAG_STARTED -> {
                    if (!comics.contains(comic)) return false;
                    dragging = comic;
                    rows.preview = new ArrayList<>(comics);
                }
                case DragEvent.ACTION_DRAG_LOCATION -> {
                    int edge = dp(56);
                    dragX = event.getX();
                    dragY = event.getY();
                    int step = dragY < edge ? -dp(6) : dragY > list.getHeight() - edge ? dp(6) : 0;
                    if (step != scrollStep) {
                        stopScrolling();
                        scrollStep = step;
                        if (step != 0) list.postOnAnimation(scroll);
                    }
                    previewAt(dragX, dragY);
                }
                case DragEvent.ACTION_DRAG_EXITED -> stopScrolling();
                case DragEvent.ACTION_DRAG_ENDED -> {
                    stopScrolling();
                    clearPreview();
                }
                case DragEvent.ACTION_DROP -> {
                    stopScrolling();
                    int destination = destinationAt(event.getX(), event.getY());
                    clearPreview();
                    if (destination < 0 || list != shelfList) return false;
                    reorderComic(comics.indexOf(comic), destination);
                }
                default -> { }
            }
            return true;
        }

        private int destinationAt(float x, float y) {
            int position = list.pointToPosition((int) x, (int) y);
            int row = position - list.getHeaderViewsCount();
            if (row < 0 || row >= rows.getCount()) return -1;
            if (rows.columns == 0) return row;
            View item = list.getChildAt(position - list.getFirstVisiblePosition());
            if (!(item instanceof ComicGridRow gridRow)) return -1;
            int column = 0;
            for (int i = 1; i < rows.columns; i++) {
                if (x < item.getLeft() + gridRow.getChildAt(i).getLeft()) break;
                column = i;
            }
            return Math.min(rows.entries.size() - 1, row * rows.columns + column);
        }

        private void previewAt(float x, float y) {
            if (rows.preview == null) return;
            int destination = destinationAt(x, y);
            int previous = rows.preview.indexOf(dragging);
            if (destination < 0 || previous == destination) return;
            Map<LibraryStore.Comic, PointF> before = new HashMap<>();
            visibleCards((comic, card, point) -> before.put(comic,
                    new PointF(point.x + card.getTranslationX(), point.y + card.getTranslationY())));
            rows.preview.remove(previous);
            rows.preview.add(destination, dragging);
            refreshRows();
            list.getViewTreeObserver().addOnPreDrawListener(new ViewTreeObserver.OnPreDrawListener() {
                @Override public boolean onPreDraw() {
                    list.getViewTreeObserver().removeOnPreDrawListener(this);
                    if (rows.preview == null) return true;
                    visibleCards((comic, card, point) -> {
                        card.animate().cancel();
                        PointF old = before.get(comic);
                        card.setTranslationX(old == null ? 0f : old.x - point.x);
                        card.setTranslationY(old == null ? 0f : old.y - point.y);
                        card.animate().translationX(0f).translationY(0f).setDuration(170).start();
                    });
                    return true;
                }
            });
        }

        private interface VisibleCard {
            void accept(LibraryStore.Comic comic, View view, PointF position);
        }

        private void visibleCards(VisibleCard visitor) {
            for (int i = 0; i < list.getChildCount(); i++) {
                View item = list.getChildAt(i);
                if (item instanceof ComicRow row && row.boundComic != null) {
                    visitor.accept(row.boundComic, row, new PointF(row.getLeft(), row.getTop()));
                } else if (item instanceof ComicGridRow grid) {
                    for (int col = 0; col < grid.getChildCount(); col++) {
                        View card = grid.getChildAt(col);
                        if (card.getVisibility() != View.VISIBLE) continue;
                        if (card.getTag() instanceof LibraryStore.Comic comic) {
                            visitor.accept(comic, card, new PointF(
                                    grid.getLeft() + card.getLeft(), grid.getTop() + card.getTop()));
                        }
                    }
                }
            }
        }

        private void clearPreview() {
            if (rows.preview == null) return;
            rows.preview = null;
            dragging = null;
            refreshRows();
        }

        private void refreshRows() {
            int first = list.getFirstVisiblePosition();
            View firstRow = list.getChildAt(0);
            int top = firstRow == null ? 0 : firstRow.getTop() - list.getPaddingTop();
            rows.notifyDataSetChanged();
            list.setSelectionFromTop(first, top);
        }

        private void stopScrolling() {
            scrollStep = 0;
            list.removeCallbacks(scroll);
        }
    }

    private void reorderComic(int index, int destination) {
        if (index < 0 || index >= comics.size() || destination < 0 || destination >= comics.size()) return;
        if (index == destination) return;
        LibraryStore.Comic selected = comics.get(flow == null
                ? Math.min((int) active.coverPosition, comics.size() - 1) : flow.selected());
        List<String> previousOrder = new ArrayList<>(active.order);
        LibraryStore.Comic moving = comics.remove(index);
        comics.add(destination, moving);
        active.order.clear();
        for (LibraryStore.Comic comic : comics) active.order.add(LibraryStore.key(comic.uri()));
        if (!save()) {
            active.order.clear();
            active.order.addAll(previousOrder);
            comics.remove(destination);
            comics.add(index, moving);
            return;
        }
        int first = shelfList.getFirstVisiblePosition();
        View firstRow = shelfList.getChildAt(0);
        int top = firstRow == null ? 0 : firstRow.getTop();
        shownSelection = -1;
        active.coverPosition = comics.indexOf(selected);
        if (flow != null) {
            flow.jumpTo(comics.indexOf(selected));
            updateSelection();
        }
        comicRows.notifyDataSetChanged();
        shelfList.setSelectionFromTop(first, top - shelfList.getPaddingTop());
    }
    private void showEmpty(boolean loading, boolean unavailable) {
        LinearLayout empty = column();
        empty.setGravity(Gravity.CENTER);
        empty.setPadding(dp(16), 0, dp(16), 0);
        root.addView(empty, new LinearLayout.LayoutParams(MATCH, dp(320)));
        if (loading) {
            empty.addView(spinner(), new LinearLayout.LayoutParams(dp(28), dp(28)));
        } else if (active == null) {
            centerMessage(empty, "Start a collection", "Choose a folder on this device.");
            gap(empty, 20);
            empty.addView(button("Add library", true, this::chooseAddMode));
        } else if (unavailable) {
            centerMessage(empty, "Folder access is unavailable", "Choose the folder again in Manage library.");
        } else {
            centerMessage(empty, "No comics here yet", "Add comic files or place them in your library folder and rescan.");
            gap(empty, 20);
            empty.addView(button("Add comics", true, this::pickFiles));
        }
    }

    private ProgressBar spinner() {
        ProgressBar progress = new ProgressBar(this);
        progress.setIndeterminateTintList(ColorStateList.valueOf(accent));
        return progress;
    }

    private void showCarousel(List<LibraryStore.Comic> contents, boolean landscape) {
        gap(root, 4);
        flow = new CoverFlow(this, new CoverFlow.Items() {
            @Override public int count() { return contents.size(); }
            @Override public String title(int index) { return contents.get(index).title(); }
            @Override public Bitmap cover(int index) { return covers.get(contents.get(index).uri().toString()); }
            @Override public void positionChanged(float position) {
                if (active != null) active.coverPosition = position;
                updateSelection();
            }
            @Override public void open(int index) {
                openShelfComic(index);
            }
        }, active.coverPosition, text, background);
        WindowMetrics metrics = getWindowManager().getCurrentWindowMetrics();
        Insets insets = metrics.getWindowInsets().getInsetsIgnoringVisibility(
                WindowInsets.Type.displayCutout());
        int viewportHeight = metrics.getBounds().height() - insets.top - insets.bottom;
        flow.setBackground(glass(30, false));
        flow.setClipToOutline(true);
        LinearLayout controls = column();
        if (landscape) {
            LinearLayout split = line();
            int carouselHeight = Math.max(dp(132), Math.min(dp(360), viewportHeight - dp(150)));
            split.addView(flow, new LinearLayout.LayoutParams(0, carouselHeight, 1));
            int controlsWidth = Math.max(dp(164), Math.min(dp(270), metrics.getBounds().width() * 34 / 100));
            LinearLayout.LayoutParams panel = new LinearLayout.LayoutParams(controlsWidth, WRAP);
            panel.leftMargin = dp(14);
            split.addView(controls, panel);
            root.addView(split, new LinearLayout.LayoutParams(MATCH, WRAP));
        } else {
            int carouselHeight = Math.max(dp(174), Math.min(dp(390), viewportHeight - dp(355)));
            LinearLayout.LayoutParams carousel = new LinearLayout.LayoutParams(MATCH, carouselHeight);
            root.addView(flow, carousel);
            gap(root, 12);
            root.addView(controls, new LinearLayout.LayoutParams(MATCH, WRAP));
        }
        LinearLayout focus = line();
        focus.setPadding(dp(7), dp(7), dp(7), dp(7));
        focus.setBackground(glass(24, false));
        LinearLayout selection = column();
        selection.setGravity(Gravity.CENTER);
        selection.setPadding(dp(8), 0, dp(8), 0);
        comicTitle = new ExpandableTitle(18, text, 2);
        selection.addView(comicTitle, new LinearLayout.LayoutParams(MATCH, WRAP));
        gap(selection, 6);
        comicPosition = label("", 12, signalColor(), true);
        comicPosition.setGravity(Gravity.CENTER);
        selection.addView(comicPosition);
        focus.addView(selection, new LinearLayout.LayoutParams(0, WRAP, 1));
        selectedFavorite = new FavoriteButton();
        focus.addView(selectedFavorite, new LinearLayout.LayoutParams(dp(48), dp(48)));
        controls.addView(focus);
        updateSelection();
        gap(controls, 12);
        controls.addView(button("Open comic", true, () -> flow.performClick()));
    }

    private void centerMessage(LinearLayout parent, String title, String details) {
        TextView heading = label(title, 22, text, true);
        heading.setGravity(Gravity.CENTER);
        parent.addView(heading);
        gap(parent, 9);
        TextView message = label(details, 15, muted, false);
        message.setGravity(Gravity.CENTER);
        message.setLineSpacing(dp(3), 1f);
        parent.addView(message);
    }

    private void updateSelection() {
        if (flow == null || comics.isEmpty()) return;
        int index = flow.selected();
        if (shownSelection == index) return;
        shownSelection = index;
        comicTitle.setText(comics.get(index).title());
        selectedFavorite.bind(comics.get(index));
        preloadCovers(index);
        comicPosition.setText((index + 1) + " / " + comics.size());
    }

    private void cancelScan() {
        scanToken++;
        if (scanning != null) scanning.cancel(true);
    }

    private void scan(boolean refreshCovers) {
        cancelScan();
        if (refreshCovers) {
            coverGeneration++;
            covers.evictAll();
            failedCovers.clear();
            pendingCovers.clear();
        }
        long token = scanToken;
        LibraryStore.Library target = active;
        LibraryStore.Library snapshot = new LibraryStore.Library(target.id, target.name, target.folder);
        snapshot.hidden.addAll(target.hidden);
        snapshot.extra.addAll(target.extra);
        snapshot.order.addAll(target.order);
        comics = List.of();
        showShelf(true, false);
        scanning = scanWorker.submit(() -> {
            LibraryStore.Shelf shelf = store.scan(snapshot);
            runOnUiThread(() -> {
                if (token != scanToken || active != target || isFinishing() || isDestroyed()) return;
                shelfCache.put(target.id, shelf);
                comics = shelf.comics();
                showShelf(false, shelf.unavailable());
            });
        });
    }

    private void preloadCovers(int index) {
        if (index < 0 || index >= comics.size()) return;
        getCover(comics.get(index));
        for (int offset = 1; offset <= 2; offset++) {
            if (index + offset < comics.size()) getCover(comics.get(index + offset));
            if (index >= offset) getCover(comics.get(index - offset));
        }
    }

    private Bitmap getCover(LibraryStore.Comic comic) {
        String key = comic.uri().toString();
        Bitmap bitmap = covers.get(key);
        if (bitmap != null || failedCovers.contains(key) || pendingCovers.size() >= 10 ||
                !pendingCovers.add(key)) return bitmap;
        long generation = coverGeneration;
        coverWorker.execute(() -> {
            Bitmap result = null;
            try {
                result = CoverCache.load(getApplicationContext(), comic, dp(240));
            } catch (Exception | OutOfMemoryError ignored) {
                // Keep the generated cover when a file has no decodable first page.
            }
            Bitmap finalResult = result;
            runOnUiThread(() -> {
                if (generation != coverGeneration || isDestroyed() || isFinishing()) return;
                pendingCovers.remove(key);
                if (finalResult == null) failedCovers.add(key);
                else covers.put(key, finalResult);
                if (flow != null) {
                    flow.invalidate();
                }
                refreshVisibleThumbnails();
                if (flow != null) preloadCovers(flow.selected());
            });
        });
        return null;
    }

    private AlertDialog.Builder dialog() {
        int theme = dark ? R.style.PanelDialogDark : R.style.PanelDialogLight;
        return new AlertDialog.Builder(new ContextThemeWrapper(this, theme)) {
            @Override public AlertDialog create() {
                AlertDialog alert = super.create();
                alert.setOnShowListener(ignored -> {
                    Window window = alert.getWindow();
                    if (window != null) {
                        secureDialog(window);
                        window.setBackgroundDrawable(new InsetDrawable(glass(30, true), dp(14), dp(8), dp(14), dp(8)));
                    }
                });
                return alert;
            }
        };
    }
    private void libraryMenu() {
        List<String> options = new ArrayList<>();
        for (LibraryStore.Library library : store.libraries) options.add(library.name);
        options.add("Add library");
        dialog().setTitle("Libraries").setItems(options.toArray(new String[0]), (dialog, which) -> {
            if (which == store.libraries.size()) chooseAddMode();
            else selectLibrary(store.libraries.get(which));
        }).setNegativeButton("Cancel", null).show();
    }

    private void chooseAddMode() {
        dialog().setTitle("Add a library").setItems(
                new String[]{"Create a library", "Add an existing library"},
                (dialog, which) -> beginFolder(which == 1)).setNegativeButton("Cancel", null).show();
    }

    private void selectLibrary(LibraryStore.Library library) {
        rememberShelfPosition();
        active = library;
        store.prefs.edit().putString("library", library.id).apply();
        showCachedShelf();
    }

    private void showCachedShelf() {
        LibraryStore.Shelf cached = shelfCache.get(active.id);
        if (cached == null) {
            scan(false);
        } else {
            cancelScan();
            comics = cached.comics();
            showShelf(false, cached.unavailable());
        }
    }

    private LibraryStore.Library byId(String id) {
        if (id == null) return null;
        for (LibraryStore.Library library : store.libraries) if (library.id.equals(id)) return library;
        return null;
    }

    private void beginFolder(boolean existing) {
        editingExisting = existing;
        draftName = "";
        draftPath = "";
        draftFolder = null;
        showFolderForm();
    }

    private EditText input(Context context, String hint, String value) {
        EditText field = new EditText(context);
        field.setTextColor(text);
        field.setHintTextColor(muted);
        field.setSingleLine(true);
        field.setTextSize(16);
        field.setMinHeight(dp(50));
        field.setHint(hint);
        field.setText(value);
        return field;
    }

    private void showFolderForm() {
        AlertDialog.Builder builder = dialog().setTitle(editingExisting ? "Add an existing library" : "Create a library");
        LinearLayout form = column();
        form.setPadding(dp(22), dp(12), dp(22), dp(6));
        form.addView(label("Library name", 14, text, true));
        folderNameInput = input(builder.getContext(), "e.g. Comics", draftName);
        folderNameInput.setContentDescription("Library name");
        form.addView(folderNameInput, new LinearLayout.LayoutParams(MATCH, WRAP));
        gap(form, 12);
        form.addView(label("Folder location", 14, text, true));
        folderPathInput = input(builder.getContext(), "Paste a folder path", draftPath);
        folderPathInput.setContentDescription("Folder location");
        form.addView(folderPathInput, new LinearLayout.LayoutParams(MATCH, WRAP));
        gap(form, 10);
        form.addView(button("Choose storage folder", false, () -> submitFolder(true)));
        ScrollView scroll = new ScrollView(builder.getContext());
        scroll.addView(form);
        folderDialog = builder.setView(scroll).setNegativeButton("Cancel", null)
                .setPositiveButton(editingExisting ? "Add" : "Create", null).create();
        folderDialog.setOnDismissListener(d -> {
            if (folderDialog == d) folderDialog = null;
        });
        folderDialog.show();
        folderDialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> submitFolder(false));
    }

    private void preserveDraft() {
        if (folderDialog == null) return;
        draftName = folderNameInput.getText().toString().trim();
        draftPath = folderPathInput.getText().toString().trim();
    }

    private void submitFolder(boolean choose) {
        preserveDraft();
        if (draftName.isEmpty()) {
            folderNameInput.setError("Enter a library name.");
            folderNameInput.requestFocus();
            return;
        }
        if (!choose && draftPath.isEmpty()) {
            folderPathInput.setError("Paste a path or choose a folder.");
            return;
        }
        Uri requested = initialFolder(draftPath);
        Uri granted = !choose && draftFolder != null && draftPath.equals(displayPath(draftFolder))
                ? draftFolder : matchingGrant(requested);
        if (!choose && granted != null) {
            if (addLibrary(draftName, granted) && folderDialog != null) folderDialog.dismiss();
            return;
        }
        if (!choose && requested == null) {
            folderPathInput.setError("Use an Android storage path or a folder URI.");
            return;
        }
        if (folderDialog != null) folderDialog.dismiss();
        launchFolderPicker(PICK_FOLDER, requested);
    }

    private void launchFolderPicker(int request, Uri initial) {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        intent.putExtra(Intent.EXTRA_LOCAL_ONLY, true);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        if (initial != null) intent.putExtra(DocumentsContract.EXTRA_INITIAL_URI, initial);
        pickerRequest = request;
        try {
            startActivityForResult(intent, request);
        } catch (RuntimeException error) {
            pickerRequest = 0;
            toast("The Android folder picker is unavailable.");
            if (request == PICK_FOLDER) showFolderForm();
        }
    }

    private Uri matchingGrant(Uri requested) {
        if (requested == null) return null;
        String id;
        try {
            id = DocumentsContract.getDocumentId(requested);
        } catch (IllegalArgumentException error) {
            return null;
        }
        for (UriPermission grant : getContentResolver().getPersistedUriPermissions()) {
            Uri uri = grant.getUri();
            if (grant.isReadPermission() && DocumentsContract.isTreeUri(uri) &&
                    TextUtils.equals(uri.getAuthority(), requested.getAuthority()) &&
                    id.equals(DocumentsContract.getTreeDocumentId(uri))) return uri;
        }
        return null;
    }

    private Uri initialFolder(String path) {
        if (path.startsWith("content://")) {
            Uri uri = Uri.parse(path);
            try {
                if (DocumentsContract.isTreeUri(uri)) {
                    return DocumentsContract.buildDocumentUriUsingTree(uri, DocumentsContract.getTreeDocumentId(uri));
                }
                if (DocumentsContract.isDocumentUri(this, uri)) return uri;
            } catch (IllegalArgumentException ignored) {
                return null;
            }
            return null;
        }
        if (path.startsWith("file://")) path = Uri.parse(path).getPath();
        if (path == null) return null;
        String primary = Environment.getExternalStorageDirectory().getAbsolutePath();
        String primaryAlias = "/storage/self/primary/";
        String id;
        if (path.startsWith(primary + "/")) id = "primary:" + path.substring(primary.length() + 1);
        else if (path.startsWith("/sdcard/")) id = "primary:" + path.substring(8);
        else if (path.startsWith(primaryAlias)) id = "primary:" + path.substring(primaryAlias.length());
        else if (path.startsWith("/storage/")) {
            String[] volume = path.substring(9).split("/", 2);
            if (volume.length < 2 || volume[1].isEmpty()) return null;
            id = volume[0] + ":" + volume[1];
        } else if (!path.isEmpty() && !path.startsWith("/") && !path.contains(":") && path.indexOf(92) < 0) {
            id = "primary:" + path;
        } else return null;
        while (id.endsWith("/")) id = id.substring(0, id.length() - 1);
        return DocumentsContract.buildDocumentUri(STORAGE, id);
    }

    private String displayPath(Uri tree) {
        if (!STORAGE.equals(tree.getAuthority())) return tree.toString();
        String[] parts = DocumentsContract.getTreeDocumentId(tree).split(":", 2);
        String root = "primary".equals(parts[0]) ? Environment.getExternalStorageDirectory().getAbsolutePath()
                : "/storage/" + parts[0];
        return root + (parts.length == 2 && !parts[1].isEmpty() ? "/" + parts[1] : "");
    }

    private boolean addLibrary(String name, Uri folder) {
        LibraryStore.Library library = new LibraryStore.Library(name, folder);
        store.libraries.add(library);
        if (!save()) {
            store.libraries.remove(library);
            return false;
        }
        store.prefs.edit().putBoolean("welcomed", true).apply();
        selectLibrary(library);
        return true;
    }

    private boolean save() {
        try {
            store.save();
            return true;
        } catch (Exception error) {
            toast("Could not save your library changes.");
            return false;
        }
    }

    private boolean remember(Uri uri, Intent data) {
        if ((data.getFlags() & Intent.FLAG_GRANT_READ_URI_PERMISSION) == 0) return false;
        try {
            getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            return true;
        } catch (SecurityException error) {
            return false;
        }
    }

    private void pickFiles() {
        if (active == null) return;
        pickerLibraryId = active.id;
        pickerRequest = PICK_FILES;
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.setType("*/*");
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        intent.putExtra(Intent.EXTRA_LOCAL_ONLY, true);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        try {
            startActivityForResult(intent, PICK_FILES);
        } catch (RuntimeException error) {
            pickerRequest = 0;
            toast("The Android file picker is unavailable.");
        }
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        pickerRequest = 0;
        whenUnlocked(() -> handlePickerResult(request, result, data));
    }

    private void handlePickerResult(int request, int result, Intent data) {
        if (request == EXPORT_BACKUP || request == IMPORT_BACKUP) {
            if (result == RESULT_OK && data != null && data.getData() != null) backupResult(request, data.getData());
            return;
        }
        if (request == PICK_FOLDER || request == CHANGE_FOLDER) {
            Uri tree = data == null ? null : data.getData();
            if (result == RESULT_OK && tree != null && remember(tree, data)) {
                if (request == CHANGE_FOLDER) {
                    changeFolder(tree);
                    return;
                }
                draftFolder = tree;
                draftPath = displayPath(tree);
                if (editingExisting && addLibrary(draftName, tree)) return;
            } else if (result == RESULT_OK) {
                toast("Android could not grant access to that folder.");
            }
            if (request == PICK_FOLDER) showFolderForm();
        } else if (request == PICK_FILES && result == RESULT_OK && data != null) {
            addFiles(data);
        }
    }

    private void changeFolder(Uri tree) {
        LibraryStore.Library library = byId(pickerLibraryId);
        if (library == null) return;
        LibraryStore.Library updated = new LibraryStore.Library(library.id, library.name, tree);
        for (Uri entry : library.extra) {
            String key = LibraryStore.key(entry);
            String mapped = ReadingData.remap(key, library.folder, tree);
            updated.extra.add(key.equals(mapped) ? entry : DocumentsContract.buildDocumentUriUsingTree(
                    tree, mapped.substring(tree.getAuthority().length() + 1)));
        }
        for (String key : library.hidden) updated.hidden.add(ReadingData.remap(key, library.folder, tree));
        for (String key : library.order) updated.order.add(ReadingData.remap(key, library.folder, tree));
        library.series.forEach((key, name) -> updated.series.put(ReadingData.remap(key, library.folder, tree), name));
        int index = store.libraries.indexOf(library);
        store.libraries.set(index, updated);
        if (save()) {
            reading.reconnect(library.folder, tree);
            shelfCache.remove(updated.id);
            selectLibrary(updated);
        }
        else store.libraries.set(index, library);
    }

    private void addFiles(Intent data) {
        LibraryStore.Library target = byId(pickerLibraryId);
        if (target == null) return;
        List<Uri> original = new ArrayList<>(target.extra);
        Set<String> originalHidden = new HashSet<>(target.hidden);
        List<Uri> selection = new ArrayList<>();
        ClipData clip = data.getClipData();
        if (clip != null) {
            for (int i = 0; i < clip.getItemCount(); i++) selection.add(clip.getItemAt(i).getUri());
        } else if (data.getData() != null) {
            selection.add(data.getData());
        }
        int allowed = 0;
        for (Uri uri : selection) {
            try {
                if (uri == null || !LibraryStore.supported(store.displayName(uri)) || !remember(uri, data)) continue;
                target.hidden.remove(LibraryStore.key(uri));
                if (!target.extra.contains(uri)) target.extra.add(uri);
                allowed++;
            } catch (Exception ignored) {
                // Other selected items can still be added.
            }
        }
        if (allowed == 0) {
            toast("No supported files could be added.");
        } else if (save()) {
            if (allowed < selection.size()) toast("Some selected files could not be added.");
            if (target == active) scan(false);
        } else {
            target.extra.clear();
            target.extra.addAll(original);
            target.hidden.clear();
            target.hidden.addAll(originalHidden);
        }
    }

    private void manageLibrary() {
        if (active == null) return;
        LibraryStore.Library library = active;
        android.app.Dialog sheet = new android.app.Dialog(this);
        LinearLayout panel = column();
        panel.setPadding(dp(22), dp(20), dp(22), dp(14));
        panel.setBackground(glass(32, true));
        LinearLayout header = line();
        LinearLayout titles = column();
        titles.addView(label("Manage library", 22, text, true));
        gap(titles, 5);
        TextView subtitle = label(library.name, 14, muted, false);
        subtitle.setMaxLines(1);
        subtitle.setEllipsize(TextUtils.TruncateAt.END);
        titles.addView(subtitle);
        header.addView(titles, new LinearLayout.LayoutParams(0, WRAP, 1));
        TextView close = button("×", false, sheet::dismiss);
        close.setContentDescription("Close library management");
        header.addView(close, new LinearLayout.LayoutParams(dp(48), dp(48)));
        panel.addView(header);
        gap(panel, 16);
        panel.addView(button("Add comics", true, () -> {
            sheet.dismiss();
            pickFiles();
        }), new LinearLayout.LayoutParams(MATCH, WRAP));
        gap(panel, 14);
        managementAction(panel, sheet, "Rename library", () -> rename(library));
        managementAction(panel, sheet, "Series", this::showSeries);
        managementAction(panel, sheet, "Rescan folder", () -> scan(true));
        managementAction(panel, sheet, "Change storage folder", () -> {
            pickerLibraryId = library.id;
            launchFolderPicker(CHANGE_FOLDER, initialFolder(library.folder.toString()));
        });
        if (!comics.isEmpty()) {
            managementAction(panel, sheet, "Remove comics from library", () -> removeComics(library));
        }
        if (!library.hidden.isEmpty()) {
            managementAction(panel, sheet, "Restore removed comics", () -> restore(library));
        }
        gap(panel, 12);
        TextView delete = button("Delete library", false, () -> {
            sheet.dismiss();
            deleteLibrary(library);
        });
        delete.setTextColor(dark ? 0xffffb3bc : 0xffa9233c);
        delete.setBackground(shape(dark ? 0xff391a27 : 0xffffe2e6, dark ? 0xff713248 : 0xffe0a0ae, 20));
        panel.addView(delete, new LinearLayout.LayoutParams(MATCH, WRAP));

        ScrollView scroll = new ScrollView(this);
        scroll.addView(panel);
        sheet.setContentView(scroll);
        Window window = sheet.getWindow();
        if (window != null) {
            secureDialog(window);
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            window.setGravity(Gravity.BOTTOM);
        }
        sheet.show();
        if (window != null) window.setLayout(MATCH, WRAP);
    }

    private void managementAction(LinearLayout panel, android.app.Dialog sheet, String title, Runnable action) {
        TextView row = button(title + "   ›", false, () -> {
            sheet.dismiss();
            action.run();
        });
        row.setContentDescription(title);
        row.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        panel.addView(row, new LinearLayout.LayoutParams(MATCH, WRAP));
        gap(panel, 6);
    }
    private void rename(LibraryStore.Library library) {
        AlertDialog.Builder builder = dialog().setTitle("Rename library");
        LinearLayout wrap = column();
        wrap.setPadding(dp(20), dp(10), dp(20), 0);
        EditText input = input(builder.getContext(), "Library name", library.name);
        wrap.addView(input, new LinearLayout.LayoutParams(MATCH, WRAP));
        AlertDialog dialog = builder.setView(wrap).setNegativeButton("Cancel", null).setPositiveButton("Save", null).show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String name = input.getText().toString().trim();
            if (name.isEmpty()) {
                input.setError("Enter a library name.");
                return;
            }
            String previous = library.name;
            library.name = name;
            if (save()) {
                dialog.dismiss();
                scan(false);
            } else library.name = previous;
        });
    }

    private void removeComics(LibraryStore.Library library) {
        List<LibraryStore.Comic> visible = comics;
        String[] titles = new String[visible.size()];
        for (int i = 0; i < titles.length; i++) titles[i] = visible.get(i).title();
        boolean[] checked = new boolean[titles.length];
        dialog().setTitle("Remove comics from library")
                .setMultiChoiceItems(titles, checked, (dialog, which, selected) -> checked[which] = selected)
                .setNegativeButton("Cancel", null).setPositiveButton("Remove", (dialog, which) -> {
                    Set<String> original = new HashSet<>(library.hidden);
                    for (int i = 0; i < checked.length; i++) {
                        if (checked[i]) library.hidden.add(LibraryStore.key(visible.get(i).uri()));
                    }
                    if (save()) scan(false);
                    else {
                        library.hidden.clear();
                        library.hidden.addAll(original);
                    }
                }).show();
    }

    private void restore(LibraryStore.Library library) {
        Set<String> hidden = new HashSet<>(library.hidden);
        library.hidden.clear();
        if (save()) scan(false);
        else library.hidden.addAll(hidden);
    }

    private void deleteLibrary(LibraryStore.Library library) {
        dialog().setTitle("Delete " + library.name + "?")
                .setMessage("Your comics will stay in device storage.")
                .setNegativeButton("Cancel", null).setPositiveButton("Delete library", (dialog, which) -> {
                    int index = store.libraries.indexOf(library);
                    store.libraries.remove(library);
                    if (!save()) {
                        store.libraries.add(index, library);
                        return;
                    }
                    shelfCache.remove(library.id);
                    active = store.libraries.isEmpty() ? null : store.libraries.get(Math.min(index, store.libraries.size() - 1));
                    store.prefs.edit().putString("library", active == null ? "" : active.id).apply();
                    showHome();
                }).show();
    }

    @Override protected void onStart() {
        super.onStart();
        appVisible = true;
        if (appLock != null && appLock.locked()) showLockScreen();
    }

    @Override protected void onStop() {
        appVisible = false;
        if (appLock != null) appLock.background();
        super.onStop();
    }

    private void whenUnlocked(Runnable action) {
        if (appLock != null && appLock.locked()) {
            pendingUnlockedActions.addLast(action);
        } else {
            action.run();
        }
    }

    private void secureDialog(Window window) {
        if (appLock != null && appLock.enabled()) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE);
    }

    private void showFullScreenDialog(Dialog dialog, View content) {
        dialog.setContentView(content);
        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(background));
            WindowManager.LayoutParams attributes = window.getAttributes();
            attributes.layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            window.setAttributes(attributes);
            window.setDecorFitsSystemWindows(false);
            secureDialog(window);
        }
        content.setOnApplyWindowInsetsListener((view, insets) -> {
            Insets safe = insets.getInsetsIgnoringVisibility(WindowInsets.Type.displayCutout());
            Insets keyboard = insets.getInsets(WindowInsets.Type.ime());
            view.setPadding(safe.left, safe.top, safe.right, Math.max(safe.bottom, keyboard.bottom));
            return insets;
        });
        dialog.show();
        if (window != null) {
            window.setLayout(MATCH, MATCH);
            window.getDecorView().post(() -> hideSystemBars(window.getDecorView()));
        }
    }

    private EditText secretField(Context context, String hint, AppLock.Type type) {
        EditText field = input(context, hint, "");
        field.setInputType(type == AppLock.Type.PIN
                ? android.text.InputType.TYPE_CLASS_NUMBER | android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD
                : android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        field.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(
                type == AppLock.Type.PIN ? 12 : 128)});
        field.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        field.setSaveEnabled(false);
        return field;
    }

    private String credentialLabel() {
        return appLock.type() == AppLock.Type.PIN ? "PIN" : "password";
    }

    private void showLockScreen() {
        if (lockScreen != null && lockScreen.isShowing()) return;
        Dialog screen = new Dialog(this, dark ? android.R.style.Theme_Material_NoActionBar
                : android.R.style.Theme_Material_Light_NoActionBar);
        lockScreen = screen;
        screen.setCancelable(false);
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(background);
        LinearLayout page = column();
        page.setGravity(Gravity.CENTER);
        page.setPadding(dp(24), dp(22), dp(24), dp(22));
        scroll.addView(page, new ScrollView.LayoutParams(MATCH, WRAP));
        LinearLayout card = column();
        card.setPadding(dp(22), dp(24), dp(22), dp(18));
        card.setBackground(glass(26, true));
        int available = getResources().getDisplayMetrics().widthPixels - dp(68);
        page.addView(card, new LinearLayout.LayoutParams(Math.min(dp(420), Math.max(dp(220), available)), WRAP));
        TextView heading = label("Comic Manager is locked", 26, text, true);
        heading.setAccessibilityHeading(true);
        card.addView(heading);
        gap(card, 9);
        card.addView(label("Enter your " + credentialLabel() + " to open your library.", 15, muted, false));
        gap(card, 12);
        EditText secret = secretField(this, credentialLabel(), appLock.type());
        card.addView(secret, new LinearLayout.LayoutParams(MATCH, WRAP));
        gap(card, 10);
        TextView error = label("", 14, signalColor(), true);
        error.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        card.addView(error);
        TextView unlock = button("Unlock", true, () -> {});
        Runnable verify = () -> {
            if (!appVisible || !screen.isShowing() || !unlock.isEnabled()) return;
            String value = secret.getText().toString();
            unlock.setEnabled(false);
            unlock.setText("Checking…");
            appLock.verify(value, result -> {
                unlock.setEnabled(true);
                unlock.setText("Unlock");
                if (!appVisible || !screen.isShowing()) return;
                if (result == null) finishUnlock(screen);
                else error.setText(result);
            });
        };
        unlock.setOnClickListener(view -> verify.run());
        card.addView(unlock, new LinearLayout.LayoutParams(MATCH, WRAP));
        secret.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_DONE);
        secret.setOnEditorActionListener((view, action, event) -> {
            if (action != android.view.inputmethod.EditorInfo.IME_ACTION_DONE) return false;
            verify.run();
            return true;
        });
        if (appLock.biometricsEnabled() && appLock.canUseBiometrics()) {
            gap(card, 8);
            card.addView(button("Unlock with fingerprint", false, () -> {
                if (!appLock.authenticateBiometric(result -> {
                    if (!appVisible || !screen.isShowing()) return;
                    if (result == null) finishUnlock(screen);
                    else error.setText(result);
                })) error.setText("Fingerprint unlock is unavailable. Enter your " + credentialLabel() + ".");
            }), new LinearLayout.LayoutParams(MATCH, WRAP));
        }
        showFullScreenDialog(screen, scroll);
    }

    private void finishUnlock(Dialog screen) {
        appLock.unlock();
        lockScreen = null;
        screen.dismiss();
        while (!pendingUnlockedActions.isEmpty()) pendingUnlockedActions.removeFirst().run();
    }

    private void lockSettings(Runnable refresh) {
        if (!appLock.enabled()) {
            chooseCredential(refresh);
            return;
        }
        String biometrics = appLock.biometricsEnabled() ? "Turn off fingerprint unlock" : "Enable fingerprint unlock";
        dialog().setTitle("App lock")
                .setItems(new String[]{"Change PIN or password", biometrics, "Turn off app lock"}, (d, action) ->
                        requireCredential(() -> {
                            switch (action) {
                                case 0 -> chooseCredential(refresh);
                                case 1 -> {
                                    if (appLock.biometricsEnabled()) {
                                        appLock.setBiometrics(false);
                                        refresh.run();
                                    } else if (!appLock.authenticateBiometric(result -> {
                                        if (result == null) {
                                            appLock.setBiometrics(true);
                                            refresh.run();
                                        } else if (appVisible) toast("Fingerprint unlock was not enabled.");
                                    })) {
                                        toast("Set up a supported fingerprint or strong biometric in Android Settings first.");
                                    }
                                }
                                case 2 -> {
                                    appLock.disable();
                                    refresh.run();
                                }
                                default -> {}
                            }
                        }))
                .setNegativeButton("Close", null).show();
    }

    private void requireCredential(Runnable authorized) {
        AlertDialog.Builder builder = dialog().setTitle("Confirm current " + credentialLabel());
        EditText secret = secretField(builder.getContext(), credentialLabel(), appLock.type());
        LinearLayout form = column();
        form.setPadding(dp(20), dp(12), dp(20), 0);
        form.addView(secret);
        AlertDialog prompt = builder.setView(form).setPositiveButton("Confirm", null)
                .setNegativeButton("Cancel", null).show();
        TextView confirm = prompt.getButton(AlertDialog.BUTTON_POSITIVE);
        confirm.setOnClickListener(v -> {
            if (appLock.locked()) return;
            confirm.setEnabled(false);
            confirm.setText("Checking…");
            appLock.verify(secret.getText().toString(), result -> {
                confirm.setEnabled(true);
                confirm.setText("Confirm");
                if (!prompt.isShowing() || appLock.locked()) return;
                if (result != null) secret.setError(result);
                else {
                    prompt.dismiss();
                    authorized.run();
                }
            });
        });
    }

    private void chooseCredential(Runnable refresh) {
        dialog().setTitle("Choose an app lock")
                .setItems(new String[]{"PIN", "Password"}, (d, type) ->
                        newCredential(type == 0 ? AppLock.Type.PIN : AppLock.Type.PASSWORD, refresh))
                .setNegativeButton("Cancel", null).show();
    }

    private void newCredential(AppLock.Type type, Runnable refresh) {
        String name = type == AppLock.Type.PIN ? "PIN" : "password";
        AlertDialog.Builder builder = dialog().setTitle("Set " + name);
        LinearLayout form = column();
        form.setPadding(dp(20), dp(12), dp(20), dp(8));
        EditText first = secretField(builder.getContext(), "New " + name, type);
        EditText second = secretField(builder.getContext(), "Confirm " + name, type);
        form.addView(first);
        gap(form, 8);
        form.addView(second);
        AlertDialog prompt = builder.setView(form).setPositiveButton("Save", null)
                .setNegativeButton("Cancel", null).show();
        TextView save = prompt.getButton(AlertDialog.BUTTON_POSITIVE);
        save.setOnClickListener(v -> {
            String value = first.getText().toString();
            String invalid = AppLock.validate(type, value);
            if (invalid != null) {
                first.setError(invalid);
                return;
            }
            if (!value.equals(second.getText().toString())) {
                second.setError("The entries don’t match.");
                return;
            }
            save.setEnabled(false);
            appLock.configure(type, value, result -> {
                if (result == null && !appVisible) appLock.background();
                if (!prompt.isShowing()) return;
                save.setEnabled(true);
                if (result != null) first.setError(result);
                else {
                    prompt.dismiss();
                    if (settingsScreen != null && settingsScreen.getWindow() != null) {
                        if (appLock.enabled()) secureDialog(settingsScreen.getWindow());
                    }
                    refresh.run();
                    toast("App lock is on.");
                }
            });
        });
    }


    private void settings() { settings(0); }

    private void settings(int scrollPosition) {
        if (settingsScreen != null && settingsScreen.isShowing()) return;
        Dialog screen = new Dialog(this, dark ? android.R.style.Theme_Material_NoActionBar
                : android.R.style.Theme_Material_Light_NoActionBar);
        settingsScreen = screen;
        screen.setOnDismissListener(d -> {
            if (settingsScreen == d) settingsScreen = null;
        });
        LinearLayout surface = column();
        surface.setBackground(amoled ? new ColorDrawable(Color.BLACK) : GlassSurface.backdrop(dark));
        LinearLayout toolbar = line();
        toolbar.setPadding(dp(18), dp(10), dp(18), dp(12));
        ImageButton back = iconButton(R.drawable.ic_chevron_down, "Back from Settings", screen::dismiss);
        back.setRotation(90f);
        toolbar.addView(back, new LinearLayout.LayoutParams(dp(48), dp(48)));
        TextView heading = label("Settings", 29, text, true);
        heading.setAccessibilityHeading(true);
        heading.setPadding(dp(14), 0, 0, 0);
        toolbar.addView(heading, new LinearLayout.LayoutParams(0, WRAP, 1));
        surface.addView(toolbar, new LinearLayout.LayoutParams(MATCH, WRAP));

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setClipToPadding(false);
        LinearLayout panel = column();
        panel.setPadding(dp(22), dp(6), dp(22), dp(24));
        scroll.addView(panel);
        surface.addView(scroll, new LinearLayout.LayoutParams(MATCH, 0, 1));

        settingsHeading(panel, "Privacy");
        LinearLayout security = line();
        security.setPadding(dp(14), dp(12), dp(12), dp(12));
        security.setBackground(glassRipple(22, false));
        LinearLayout securityCopy = column();
        securityCopy.addView(label("App lock", 17, text, true));
        gap(securityCopy, 5);
        TextView lockState = label("", 14, muted, false);
        securityCopy.addView(lockState);
        security.addView(securityCopy, new LinearLayout.LayoutParams(0, WRAP, 1));
        Runnable refreshLock = () -> {
            lockState.setText(!appLock.enabled() ? "Off · Set a PIN or password"
                    : (appLock.type() == AppLock.Type.PIN ? "PIN enabled" : "Password enabled")
                    + (appLock.biometricsEnabled() ? " · Fingerprint unlock on" : ""));
            Window window = screen.getWindow();
            if (window != null) {
                if (appLock.enabled()) secureDialog(window);
                else window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE);
            }
        };
        ImageButton lockArrow = iconButton(R.drawable.ic_chevron_down, "Configure app lock",
                () -> lockSettings(refreshLock));
        lockArrow.setRotation(-90f);
        security.addView(lockArrow, new LinearLayout.LayoutParams(dp(48), dp(48)));
        security.setOnClickListener(v -> lockSettings(refreshLock));
        panel.addView(security, new LinearLayout.LayoutParams(MATCH, WRAP));
        refreshLock.run();

        gap(panel, 23);
        settingsHeading(panel, "Appearance");
        RadioGroup themes = new RadioGroup(this);
        themes.setOrientation(LinearLayout.VERTICAL);
        themes.setPadding(dp(12), dp(5), dp(12), dp(5));
        themes.setBackground(glass(22, false));
        String[] choices = {"Follow device", "Light theme", "Dark theme", "AMOLED"};
        int[] ids = new int[choices.length];
        for (int i = 0; i < choices.length; i++) {
            RadioButton choice = new RadioButton(this);
            ids[i] = View.generateViewId();
            choice.setId(ids[i]);
            choice.setText(choices[i]);
            choice.setTextSize(15);
            choice.setTextColor(text);
            choice.setButtonTintList(settingTint());
            choice.setMinHeight(dp(48));
            choice.setPadding(dp(8), 0, dp(8), 0);
            themes.addView(choice, new RadioGroup.LayoutParams(MATCH, WRAP));
        }
        themes.check(ids[themeChoice()]);
        panel.addView(themes, new LinearLayout.LayoutParams(MATCH, WRAP));

        gap(panel, 10);
        settingToggle(panel, "Grid view", "Show comic covers and titles in your saved library order.",
                "libraryGrid", false);

        gap(panel, 23);
        settingsHeading(panel, "Reader");
        settingToggle(panel, "Show page indicator", "Display your page number while reading.", "pageIndicator", true);
        settingToggle(panel, "Keep screen awake", "Prevent the screen from dimming while a comic is open.", "readerAwake", false);
        settingToggle(panel, "Resume reading", "Reopen comics at your last-read page.", "readerResume", true);
        settingToggle(panel, "Double-tap to zoom", "Use two quick taps to zoom in or out.", "readerDoubleTap", true);
        settingToggle(panel, "Right-to-left by default", "Swipe right for the next manga page.", "defaultRtl", false);
        if (reader == null) {
            gap(panel, 23);
            settingsHeading(panel, "Storage");
            panel.addView(button("Backup and restore", false, this::backupMenu), new LinearLayout.LayoutParams(MATCH, WRAP));
        }
        showFullScreenDialog(screen, surface);
        if (scrollPosition > 0) scroll.post(() -> scroll.scrollTo(0, scrollPosition));
        themes.setOnCheckedChangeListener((group, checkedId) -> {
            int theme = checkedId == ids[1] ? 1 : checkedId == ids[2] ? 2 : checkedId == ids[3] ? 3 : 0;
            store.prefs.edit().putInt("theme", theme).apply();
            boolean nextDark = darkForTheme(getResources().getConfiguration());
            if (nextDark == dark && amoled == (theme == 3)) return;
            dark = nextDark;
            palette();
            if (reader == null) {
                rememberShelfPosition();
                showHome();
            }
            int offset = scroll.getScrollY();
            settingsScreen = null;
            screen.dismiss();
            settings(offset);
        });
    }

    private void settingsHeading(LinearLayout panel, String title) {
        TextView heading = label(title, 17, accent, true);
        heading.setAccessibilityHeading(true);
        panel.addView(heading);
        gap(panel, 8);
    }
    private ColorStateList settingTint() {
        return new ColorStateList(new int[][]{new int[]{android.R.attr.state_checked}, new int[0]},
                new int[]{accent, muted});
    }

    private void settingToggle(LinearLayout panel, String title, String detail, String key, boolean defaultValue) {
        LinearLayout card = line();
        card.setPadding(dp(16), dp(12), dp(12), dp(12));
        card.setMinimumHeight(dp(68));
        card.setFocusable(true);
        card.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        card.setContentDescription(title + ". " + detail);
        card.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override public void onInitializeAccessibilityNodeInfo(
                    View host, android.view.accessibility.AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.setClassName(Switch.class.getName());
                info.setCheckable(true);
                info.setChecked(store.prefs.getBoolean(key, defaultValue));
            }
        });
        LinearLayout copy = column();
        copy.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        copy.addView(label(title, 15, text, true));
        gap(copy, 5);
        copy.addView(label(detail, 13, muted, false));
        card.addView(copy, new LinearLayout.LayoutParams(0, WRAP, 1));
        TextView state = label("", 13, text, true);
        state.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        state.setGravity(Gravity.CENTER);
        state.setMinimumHeight(dp(30));
        LinearLayout.LayoutParams stateParams = new LinearLayout.LayoutParams(dp(48), WRAP);
        stateParams.setMarginStart(dp(12));
        card.addView(state, stateParams);
        LinearLayout.LayoutParams cardParams = new LinearLayout.LayoutParams(MATCH, WRAP);
        cardParams.bottomMargin = dp(8);
        panel.addView(card, cardParams);
        Runnable updateTile = () -> {
            boolean checked = store.prefs.getBoolean(key, defaultValue);
            state.setText(checked ? "On" : "Off");
            state.setTextColor(checked ? onAccent : muted);
            state.setBackground(checked ? shape(accent, 0, 10) : glass(10, true));
        };
        card.setBackground(glassRipple(20, false));
        updateTile.run();
        card.setOnClickListener(view -> {
            boolean checked = !store.prefs.getBoolean(key, defaultValue);
            store.prefs.edit().putBoolean(key, checked).apply();
            updateTile.run();
            if (key.equals("libraryGrid")) {
                for (LibraryStore.Library library : store.libraries) {
                    library.listPosition = library.listTop = 0;
                }
                if (reader == null) showHome();
                return;
            }
            if (reader == null) return;
            switch (key) {
                case "pageIndicator" -> updatePageBadge(reader.page());
                case "readerAwake" -> reader.setKeepScreenOn(checked);
                case "readerDoubleTap" -> reader.setDoubleTapZoom(checked);
                case "defaultRtl" -> { if (openedReadingKey != null) reader.setRtl(reading.rtl(openedReadingKey)); }
                default -> { }
            }
        });
    }
    private record LibraryComic(LibraryStore.Library library, LibraryStore.Comic comic) {
        String key() { return LibraryStore.key(comic.uri()); }
    }

    private void collectComics(java.util.function.Consumer<List<LibraryComic>> ready) {
        List<LibraryStore.Library> libraries = new ArrayList<>();
        Map<String, List<LibraryStore.Comic>> cached = new HashMap<>();
        for (LibraryStore.Library library : store.libraries) {
            LibraryStore.Shelf shelf = shelfCache.get(library.id);
            if (shelf != null && !shelf.unavailable()) cached.put(library.id, new ArrayList<>(shelf.comics()));
            LibraryStore.Library snapshot = new LibraryStore.Library(library.id, library.name, library.folder);
            snapshot.extra.addAll(library.extra);
            snapshot.hidden.addAll(library.hidden);
            snapshot.order.addAll(library.order);
            libraries.add(snapshot);
        }
        scanWorker.execute(() -> {
            List<LibraryComic> entries = new ArrayList<>();
            for (LibraryStore.Library library : libraries) {
                List<LibraryStore.Comic> matches = cached.get(library.id);
                if (matches == null) matches = store.scan(library).comics();
                for (LibraryStore.Comic comic : matches) {
                    entries.add(new LibraryComic(library, comic));
                }
            }
            runOnUiThread(() -> {
                if (!isFinishing() && !isDestroyed()) ready.accept(entries);
            });
        });
    }

    private void searchLibraries() {
        AlertDialog.Builder builder = dialog().setTitle("Search libraries");
        LinearLayout panel = column();
        panel.setPadding(dp(16), 0, dp(16), dp(8));
        EditText query = input(builder.getContext(), "Comic title", "");
        query.setSingleLine(true);
        android.widget.Spinner filter = new android.widget.Spinner(builder.getContext());
        ArrayAdapter<String> filters = new ArrayAdapter<>(builder.getContext(), android.R.layout.simple_spinner_item,
                new String[]{"All comics", "Unread", "In progress", "Finished", "Favorites"});
        filters.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        filter.setAdapter(filters);
        panel.addView(query);
        panel.addView(filter);
        TextView status = label("Scanning libraries…", 14, muted, false);
        panel.addView(status);
        ListView results = new ListView(builder.getContext());
        panel.addView(results, new LinearLayout.LayoutParams(MATCH, dp(310)));
        List<LibraryComic> all = new ArrayList<>();
        List<LibraryComic> visible = new ArrayList<>();
        BaseAdapter labels = new BaseAdapter() {
            @Override public int getCount() { return visible.size(); }
            @Override public LibraryComic getItem(int position) { return visible.get(position); }
            @Override public long getItemId(int position) { return position; }
            @Override public View getView(int position, View recycled, ViewGroup parent) {
                LibraryComic entry = getItem(position);
                LinearLayout row = column();
                row.setPadding(dp(12), dp(9), dp(12), dp(9));
                ExpandableTitle heading = new ExpandableTitle(16, text, 2);
                heading.setText(entry.comic().title());
                row.addView(heading, new LinearLayout.LayoutParams(MATCH, WRAP));
                gap(row, 5);
                row.addView(label(entry.library().name + " · " + readingStatus(entry.key()), 13, muted, false));
                return row;
            }
        };
        results.setAdapter(labels);
        AlertDialog alert = builder.setView(panel).setNegativeButton("Close", null).show();
        Runnable refresh = () -> {
            String needle = query.getText().toString().trim().toLowerCase(Locale.ROOT);
            int selected = filter.getSelectedItemPosition();
            visible.clear();
            for (LibraryComic entry : all) {
                String key = entry.key();
                boolean finished = reading.finished(key);
                boolean started = reading.total(key) > 0 || reading.page(key) > 0;
                if (!entry.comic().title().toLowerCase(Locale.ROOT).contains(needle) ||
                        selected == 1 && (started || finished) || selected == 2 && (!started || finished) ||
                        selected == 3 && !finished || selected == 4 && !reading.favorite(key)) continue;
                visible.add(entry);
            }
            labels.notifyDataSetChanged();
            status.setText(visible.isEmpty() ? "No matching comics" : visible.size() + " comics");
        };
        query.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) { refresh.run(); }
            @Override public void afterTextChanged(android.text.Editable s) {}
        });
        filter.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                if (!all.isEmpty()) refresh.run();
            }
            @Override public void onNothingSelected(AdapterView<?> parent) {}
        });
        results.setOnItemClickListener((parent, view, position, id) -> {
            LibraryComic entry = visible.get(position);
            LibraryStore.Library library = byId(entry.library().id);
            if (library == null) return;
            alert.dismiss();
            rememberShelfPosition();
            cancelScan();
            active = library;
            comics = new ArrayList<>();
            for (LibraryComic item : all) if (item.library().id.equals(library.id)) comics.add(item.comic());
            store.prefs.edit().putString("library", library.id).apply();
            openComic(entry.comic());
        });
        collectComics(entries -> {
            if (!alert.isShowing()) return;
            all.addAll(entries);
            refresh.run();
        });
    }

    private String readingStatus(String key) {
        if (reading.finished(key)) return "Finished";
        int count = reading.total(key);
        if (count > 0) return "Page " + Math.min(count, reading.page(key) + 1) + " of " + count;
        int previousPage = reading.page(key);
        return previousPage > 0 ? "Page " + (previousPage + 1) : "Unread";
    }

    private void continueShelf(LinearLayout shelf) {
        List<LibraryStore.Comic> recent = new ArrayList<>();
        for (LibraryStore.Comic comic : comics) {
            if (reading.recent(LibraryStore.key(comic.uri())) > 0) recent.add(comic);
        }
        if (recent.isEmpty()) return;
        recent.sort(Comparator.comparingLong((LibraryStore.Comic comic) ->
                reading.recent(LibraryStore.key(comic.uri()))).reversed());
        gap(shelf, 16);
        shelf.addView(label("Continue reading", 20, text, true));
        for (LibraryStore.Comic comic : recent.subList(0, Math.min(3, recent.size()))) {
            String key = LibraryStore.key(comic.uri());
            gap(shelf, 8);
            LinearLayout card = column();
            card.setPadding(dp(12), 0, dp(12), dp(10));
            card.setBackground(glass(18, false));
            ExpandableTitle title = new ExpandableTitle(16, text, 2);
            title.setText(comic.title());
            card.setPadding(dp(14), dp(12), dp(14), dp(10));
            card.setBackground(glassRipple(20, false));
            card.setOnClickListener(view -> {
                rememberShelfPosition();
                openComic(comic, true);
            });
            card.addView(title, new LinearLayout.LayoutParams(MATCH, WRAP));
            TextView state = label(readingStatus(key), 13, muted, false);
            state.setPadding(0, dp(4), 0, dp(5));
            card.addView(state);
            ProgressBar progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
            int total = Math.max(1, reading.total(key));
            progress.setMax(total);
            progress.setProgress(reading.finished(key) ? total : Math.min(total, reading.page(key) + 1));
            progress.setProgressTintList(ColorStateList.valueOf(signalColor()));
            card.addView(progress, new LinearLayout.LayoutParams(MATCH, dp(8)));
            shelf.addView(card, new LinearLayout.LayoutParams(MATCH, WRAP));
        }
    }

    private Map<String, List<LibraryStore.Comic>> seriesGroups() {
        Map<String, List<LibraryStore.Comic>> groups = new LinkedHashMap<>();
        if (active == null) return groups;
        for (LibraryStore.Comic comic : comics) {
            String title = active.series.get(LibraryStore.key(comic.uri()));
            if (title != null && !title.isBlank()) groups.computeIfAbsent(title, ignored -> new ArrayList<>()).add(comic);
        }
        return groups;
    }

    private void showSeries() {
        Map<String, List<LibraryStore.Comic>> groups = seriesGroups();
        List<String> names = new ArrayList<>(groups.keySet());
        names.add("Create or edit a series");
        String[] entries = names.stream().map(name -> groups.containsKey(name)
                ? name + " · " + groups.get(name).size() + " volumes" : name).toArray(String[]::new);
        dialog().setTitle("Series").setItems(entries, (d, index) -> {
            if (index == groups.size()) {
                editSeries();
                return;
            }
            List<LibraryStore.Comic> volumes = groups.get(names.get(index));
            dialog().setTitle(names.get(index)).setItems(volumes.stream().map(LibraryStore.Comic::title)
                    .toArray(String[]::new), (v, number) -> openShelfComic(comics.indexOf(volumes.get(number))))
                    .setPositiveButton("Edit series", (v, ignored) -> chooseSeriesVolumes(names.get(index)))
                    .setNegativeButton("Close", null).show();
        }).setNegativeButton("Close", null).show();
    }

    private void editSeries() {
        AlertDialog.Builder builder = dialog().setTitle("Series name");
        EditText name = input(builder.getContext(), "Series name", "");
        builder.setView(name).setPositiveButton("Choose volumes", (d, which) -> {
            String title = name.getText().toString().trim();
            if (title.isEmpty()) toast("Enter a series name.");
            else chooseSeriesVolumes(title);
        }).setNegativeButton("Cancel", null).show();
    }

    private void chooseSeriesVolumes(String name) {
        LibraryStore.Library library = active;
        List<LibraryStore.Comic> entries = new ArrayList<>(comics);
        boolean[] checked = new boolean[entries.size()];
        for (int i = 0; i < entries.size(); i++) {
            checked[i] = name.equals(library.series.get(LibraryStore.key(entries.get(i).uri())));
        }
        dialog().setTitle(name + " · Volumes")
                .setMultiChoiceItems(entries.stream().map(LibraryStore.Comic::title).toArray(String[]::new),
                        checked, (d, index, selected) -> checked[index] = selected)
                .setPositiveButton("Save", (d, which) -> {
                    Map<String, String> previousGroups = new LinkedHashMap<>(library.series);
                    for (int i = 0; i < entries.size(); i++) {
                        String key = LibraryStore.key(entries.get(i).uri());
                        if (checked[i]) library.series.put(key, name);
                        else if (name.equals(library.series.get(key))) library.series.remove(key);
                    }
                    if (!save()) {
                        library.series.clear();
                        library.series.putAll(previousGroups);
                    }
                }).setNegativeButton("Cancel", null).show();
    }

    private LibraryStore.Comic nextVolume(LibraryStore.Comic comic) {
        if (active == null) return null;
        String series = active.series.get(LibraryStore.key(comic.uri()));
        if (series == null) return null;
        List<LibraryStore.Comic> volumes = seriesGroups().get(series);
        if (volumes == null) return null;
        for (int i = 0; i + 1 < volumes.size(); i++) {
            if (LibraryStore.key(volumes.get(i).uri()).equals(LibraryStore.key(comic.uri()))) return volumes.get(i + 1);
        }
        return null;
    }

    private void backupMenu() {
        dialog().setTitle("Backup and restore").setItems(new String[]{"Export backup", "Restore from backup"},
                (d, index) -> pickBackup(index == 0)).setNegativeButton("Close", null).show();
    }

    private void pickBackup(boolean export) {
        Intent picker = new Intent(export ? Intent.ACTION_CREATE_DOCUMENT : Intent.ACTION_OPEN_DOCUMENT);
        picker.setType(export ? "application/json" : "*/*");
        picker.addCategory(Intent.CATEGORY_OPENABLE);
        picker.putExtra(Intent.EXTRA_LOCAL_ONLY, true);
        if (export) picker.putExtra(Intent.EXTRA_TITLE, "comic-manager-backup.json");
        try {
            startActivityForResult(picker, export ? EXPORT_BACKUP : IMPORT_BACKUP);
        } catch (ActivityNotFoundException unavailable) {
            toast("Android file picker is unavailable.");
        }
    }
    private void backupResult(int request, Uri file) {
        try {
            if (request == EXPORT_BACKUP) {
                JSONObject backup = new JSONObject().put("version", 1).put("libraries", store.encode())
                        .put("reading", reading.exportState());
                try (java.io.OutputStream output = getContentResolver().openOutputStream(file, "wt")) {
                    if (output == null) throw new java.io.IOException("The file could not be opened");
                    output.write(backup.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
                }
                toast("Backup exported.");
                return;
            }
            java.io.ByteArrayOutputStream data = new java.io.ByteArrayOutputStream();
            try (java.io.InputStream input = getContentResolver().openInputStream(file)) {
                if (input == null) throw new java.io.IOException("The file could not be opened");
                byte[] block = new byte[8192];
                int count;
                while ((count = input.read(block)) != -1) {
                    if (data.size() + count > 12 * 1024 * 1024) throw new java.io.IOException("Backup is too large");
                    data.write(block, 0, count);
                }
            }
            JSONObject backup = new JSONObject(data.toString("UTF-8"));
            if (backup.getInt("version") != 1) throw new java.io.IOException("Unsupported backup version");
            List<LibraryStore.Library> restored = LibraryStore.decode(backup.getJSONArray("libraries"));
            JSONObject savedReading = backup.getJSONObject("reading");
            dialog().setTitle("Restore backup?")
                    .setMessage("Libraries from this backup will be added or updated. Reconnect folders through Manage → Change storage folder if Android needs access.")
                    .setPositiveButton("Restore", (d, which) -> restoreBackup(restored, savedReading))
                    .setNegativeButton("Cancel", null).show();
        } catch (Exception error) {
            toast("Could not " + (request == EXPORT_BACKUP ? "export the backup." : "read this backup."));
        }
    }

    private void restoreBackup(List<LibraryStore.Library> restored, JSONObject state) {
        List<LibraryStore.Library> previousLibraries = new ArrayList<>(store.libraries);
        for (LibraryStore.Library library : restored) {
            LibraryStore.Library existing = byId(library.id);
            if (existing != null) store.libraries.set(store.libraries.indexOf(existing), library);
            else store.libraries.add(library);
        }
        if (!save()) {
            store.libraries.clear();
            store.libraries.addAll(previousLibraries);
            return;
        }
        reading.importState(state);
        shelfCache.evictAll();
        store.prefs.edit().putBoolean("welcomed", true).apply();
        if (!restored.isEmpty()) selectLibrary(restored.get(0));
        else showHome();
        toast("Backup restored.");
    }


    private void openComic(LibraryStore.Comic comic) {
        openComic(comic, false);
    }

    private void openComic(LibraryStore.Comic comic, boolean resume) {
        if (reader != null || isOpening) return;
        isOpening = true;
        flow = null;
        shownSelection = -1;
        long token = ++readerToken;
        LinearLayout loading = column();

        loading.setGravity(Gravity.CENTER);
        loading.setPadding(dp(25), 0, dp(25), 0);
        loading.addView(spinner(), new LinearLayout.LayoutParams(dp(31), dp(31)));
        gap(loading, 19);
        centerMessage(loading, "Opening comic", comic.title());
        gap(loading, 20);
        loading.addView(button("Cancel", false, this::closeReader));
        setShelfContent(loading);

        opening = readerWorker.submit(() -> {
            ComicSource source = null;
            String error = null;
            try {
                source = ComicSource.open(getApplicationContext(), comic, false);
            } catch (Exception | OutOfMemoryError problem) {
                error = problem.getMessage();
            }
            ComicSource loaded = source;
            String message = error;
            runOnUiThread(() -> {
                if (token != readerToken || isDestroyed() || isFinishing()) {
                    if (loaded != null) loaded.close();
                    return;
                }
                isOpening = false;
                if (loaded == null) {
                    showHome();
                    whenUnlocked(() -> dialog().setTitle("Couldn’t open comic").setMessage(
                            TextUtils.isEmpty(message) ? "The comic could not be decoded." : message)
                            .setPositiveButton("OK", null).show());
                } else showReader(comic, loaded, resume);
            });
        });
    }

    private void showReader(LibraryStore.Comic comic, ComicSource source, boolean resume) {
        systemBars();
        FrameLayout frame = new FrameLayout(this);
        frame.setBackgroundColor(Color.BLACK);
        String key = LibraryStore.key(comic.uri());
        int initialPage = resume || store.prefs.getBoolean("readerResume", true)
                ? Math.min(source.pages.size() - 1, Math.max(0, reading.page(key))) : 0;
        totalPages = source.pages.size();
        openedReadingKey = key;
        reading.progress(key, Math.min(totalPages - 1, reading.page(key)), totalPages, true, false);
        LibraryStore.Comic nextInSeries = nextVolume(comic);

        reader = new ReaderView(this, source, readerWorker, initialPage, new ReaderView.Listener() {
            @Override public void pageChanged(int page) {
                updatePageBadge(page);
                reading.progress(key, page, totalPages, false, page + 1 == totalPages);
            }

            @Override public void toggleControls() {
                readerControls.setVisibility(readerControls.getVisibility() == View.VISIBLE ? View.GONE : View.VISIBLE);
            }
        });
        reader.setRtl(reading.rtl(key));
        reader.setKeepScreenOn(store.prefs.getBoolean("readerAwake", false));
        reader.setDoubleTapZoom(store.prefs.getBoolean("readerDoubleTap", true));
        frame.addView(reader, new FrameLayout.LayoutParams(MATCH, MATCH));

        LinearLayout controls = line();
        controls.setPadding(dp(12), dp(12), dp(12), dp(12));
        controls.setBackground(glass(26, true));
        TextView back = readerButton("‹", "Back to library", this::closeReader);
        controls.addView(back, new LinearLayout.LayoutParams(dp(48), dp(48)));
        ExpandableTitle title = new ExpandableTitle(15, text, 1);
        title.setText(comic.title());
        LinearLayout.LayoutParams titleParams = new LinearLayout.LayoutParams(0, WRAP, 1);
        titleParams.leftMargin = dp(12);
        controls.addView(title, titleParams);
        controls.addView(readerButton("Pages", "Page picker", () -> pagePicker(source, key)));
        controls.addView(readerButton("⋯", "Reader options", () -> readerOptions(source, key)));
        FrameLayout.LayoutParams toolbar = new FrameLayout.LayoutParams(MATCH, WRAP, Gravity.TOP);
        toolbar.setMargins(dp(12), dp(8), dp(12), 0);
        frame.addView(controls, toolbar);
        readerControls = controls;
        readerControls.setVisibility(View.GONE);

        pageBadge = label("", 12, text, true);
        pageBadge.setGravity(Gravity.CENTER);
        pageBadge.setPadding(dp(12), dp(7), dp(12), dp(7));
        pageBadge.setBackground(glass(22, true));
        FrameLayout.LayoutParams badge = new FrameLayout.LayoutParams(WRAP, WRAP, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        badge.bottomMargin = dp(19);
        frame.addView(pageBadge, badge);
        nextVolumeButton = nextInSeries == null ? null : readerButton("Next volume", "Open next volume", () -> {
            reading.progress(key, reader.page(), totalPages, false, true);
            closeReader();
            openComic(nextInSeries);
        });
        FrameLayout.LayoutParams nextParams = new FrameLayout.LayoutParams(WRAP, WRAP,
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        if (nextVolumeButton != null) frame.addView(nextVolumeButton, nextParams);
        frame.setOnApplyWindowInsetsListener((view, insets) -> {
            android.graphics.Insets safe = insets.getInsetsIgnoringVisibility(
                    WindowInsets.Type.displayCutout());
            controls.setPadding(dp(12) + safe.left, dp(12) + safe.top,
                    dp(12) + safe.right, dp(12));
            int bottomMargin = dp(19) + safe.bottom;
            if (nextVolumeButton != null && nextParams.bottomMargin != bottomMargin + dp(48)) {
                nextParams.bottomMargin = bottomMargin + dp(48);
                nextVolumeButton.setLayoutParams(nextParams);
            }
            if (badge.bottomMargin != bottomMargin) {
                badge.bottomMargin = bottomMargin;
                pageBadge.setLayoutParams(badge);
            }
            return insets;
        });
        updatePageBadge(reader.page());
        setContentView(frame);
    }

    private void pagePicker(ComicSource source, String key) {
        AlertDialog.Builder builder = dialog().setTitle("Jump to page");
        PagePicker picker = new PagePicker(builder.getContext(), source, readerWorker, reading.bookmarks(key));
        AlertDialog alert = builder.setAdapter(picker, (d, page) -> reader.jumpTo(page))
                .setNegativeButton("Close", null).create();
        alert.setOnDismissListener(d -> picker.close());
        alert.show();
        alert.getListView().setSelection(reader.page());
    }

    private void readerOptions(ComicSource source, String key) {
        int page = reader.page();
        boolean marked = reading.bookmarks(key).contains(page);
        String[] options = {marked ? "Remove bookmark" : "Bookmark this page", "Bookmarks", "Reading mode",
                "Mark finished", "Settings"};
        dialog().setTitle("Reader options").setItems(options, (d, index) -> {
            switch (index) {
                case 0 -> toast(reading.toggleBookmark(key, page) ? "Page bookmarked." : "Bookmark removed.");
                case 1 -> {
                    List<Integer> marks = new ArrayList<>(reading.bookmarks(key));
                    marks.removeIf(number -> number >= source.pages.size());
                    if (marks.isEmpty()) toast("No bookmarks yet.");
                    else dialog().setTitle("Bookmarks").setItems(marks.stream().map(number -> "Page " + (number + 1))
                            .toArray(String[]::new), (b, which) -> reader.jumpTo(marks.get(which)))
                            .setNegativeButton("Close", null).show();
                }
                case 2 -> {
                    String modeKey = "mode:" + key;
                    int selected = !store.prefs.contains(modeKey) ? 0 : reading.rtl(key) ? 2 : 1;
                    dialog().setTitle("Reading mode")
                            .setSingleChoiceItems(new String[]{"Use default", "Vertical scrolling", "Right-to-left pages"},
                                    selected, (choice, mode) -> {
                                        SharedPreferences.Editor edit = store.prefs.edit();
                                        if (mode == 0) edit.remove(modeKey);
                                        else edit.putBoolean(modeKey, mode == 2);
                                        edit.apply();
                                        reader.setRtl(reading.rtl(key));
                                        choice.dismiss();
                                    }).setNegativeButton("Cancel", null).show();
                }
                case 3 -> {
                    reading.progress(key, reader.page(), totalPages, false, true);
                    toast("Marked as finished.");
                }
                case 4 -> settings();
                default -> {}
            }
        }).setNegativeButton("Close", null).show();
    }

    private TextView readerButton(String name, String description, Runnable action) {
        TextView button = label(name, 14, accent, true);
        button.setGravity(Gravity.CENTER);
        button.setMinHeight(dp(48));
        button.setPadding(dp(12), 0, dp(12), 0);
        button.setBackground(glassRipple(22, false));
        button.setContentDescription(description);
        button.setOnClickListener(view -> action.run());
        return button;
    }

    private void updatePageBadge(int page) {
        if (pageBadge == null) return;
        if (nextVolumeButton != null) nextVolumeButton.setVisibility(page + 1 == totalPages ? View.VISIBLE : View.GONE);
        boolean enabled = store.prefs.getBoolean("pageIndicator", true);
        pageBadge.setVisibility(enabled ? View.VISIBLE : View.GONE);
        pageBadge.setText((page + 1) + " / " + totalPages);
        pageBadge.setContentDescription("Page " + (page + 1) + " of " + totalPages);
    }

    private void closeReader() {
        readerToken++;
        if (isOpening && opening != null) opening.cancel(true);
        isOpening = false;
        if (reader != null) reader.release();
        reader = null;
        readerControls = null;
        pageBadge = null;
        nextVolumeButton = null;
        openedReadingKey = null;
        showHome();
    }

    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show();
    }

    @SuppressWarnings("deprecation")
    @Override public void onBackPressed() {
        if (appLock != null && appLock.locked()) return;
        if (reader != null || isOpening) closeReader();
        else super.onBackPressed();
    }

    @Override protected void onDestroy() {
        if (appLock != null) appLock.close();
        if (lockScreen != null) lockScreen.dismiss();
        if (settingsScreen != null) settingsScreen.dismiss();
        pendingUnlockedActions.clear();
        readerToken++;
        if (isOpening && opening != null) opening.cancel(true);
        if (reader != null) reader.release();
        cancelScan();
        scanWorker.shutdownNow();
        coverWorker.shutdownNow();
        readerWorker.shutdown();
        super.onDestroy();
    }
}
