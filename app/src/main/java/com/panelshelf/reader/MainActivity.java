package com.panelshelf.reader;

import android.app.Activity;
import android.app.AlertDialog;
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

import java.util.*;
import java.util.concurrent.*;

public final class MainActivity extends Activity {
    private static final int PICK_FOLDER = 41;
    private static final int PICK_FILES = 42;
    private static final int CHANGE_FOLDER = 43;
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
    private LibraryStore.Library active;
    private List<LibraryStore.Comic> comics = List.of();
    private LinearLayout root;
    private CoverFlow flow;
    private final LruCache<String, LibraryStore.Shelf> shelfCache = new LruCache<>(6);
    private ListView shelfList;
    private ComicRows comicRows;
    private TextView orderButton;
    private boolean ordering;
    private int shownSelection = -1;
    private float rotatedHeaderFraction;
    private float rotatedRowFraction = -1;
    private TextView comicTitle, comicPosition, previous, next;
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
        try {
            store = new LibraryStore(this);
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
        if (pickerRequest == 0 && state != null && state.getBoolean("folderDialog")) showFolderForm();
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
        background = amoled ? Color.BLACK : dark ? 0xff281c2e : 0xffdecfd3;
        text = dark ? 0xfffff5fb : 0xff2c1c2f;
        muted = dark ? 0xffdfc8db : 0xff534055;
        accent = dark ? 0xffffd0e6 : 0xff793d62;
        onAccent = dark ? 0xff321828 : 0xff381e30;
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

    private GlassSurface glass(int radius, boolean raised) {
        if (amoled) {
            return new GlassSurface(dp(radius), raised ? 0xff211b22 : 0xff151216,
                    raised ? 0xff100d11 : 0xff080709, 0x99bfa0b8, 0x585c4256);
        }
        if (dark) {
            return new GlassSurface(dp(radius), raised ? 0xf15d3f5b : 0x9b70516f,
                    raised ? 0xf036253d : 0x8036263d, 0xadffdef1, 0x38a27699);
        }
        return new GlassSurface(dp(radius), raised ? 0xffe7d7dc : 0xdce6d5dd,
                raised ? 0xf4f6e4ef : 0x96f3ddeb, 0xf5ffffff, 0x70af83a0);
    }

    private RippleDrawable glassRipple(int radius, boolean primary) {
        GlassSurface fill = glass(radius, false);
        if (primary) {
            fill = dark
                    ? new GlassSurface(dp(radius), 0xffffdfc9, 0xffefb7e0, Color.WHITE, 0xffcc8bbb)
                    : new GlassSurface(dp(radius), 0xffe3b9bb, 0xffcc9fbf, 0xffedcbd0, 0xffa47b99);
        }
        return new RippleDrawable(ColorStateList.valueOf(primary ? 0x33a45f87 : 0x33b374a3),
                fill, shape(Color.WHITE, 0, radius));
    }

    private TextView button(String value, boolean primary, Runnable action) {
        TextView view = label(value, 14, primary ? onAccent : text, true);
        view.setGravity(Gravity.CENTER);
        view.setMinHeight(dp(48));
        view.setPadding(dp(14), dp(8), dp(14), dp(8));
        view.setBackground(glassRipple(primary ? 26 : 21, primary));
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
        content.setGravity(Gravity.CENTER_HORIZONTAL);
        content.setPadding(dp(22), dp(27), dp(22), dp(22));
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
        brand.setGravity(Gravity.CENTER);
        content.addView(brand);
        gap(content, 10);
        TextView tagline = label("Your comics, offline", 23, accent, true);
        tagline.setGravity(Gravity.CENTER);
        content.addView(tagline);
        gap(content, 15);
        TextView description = label("Choose a folder to browse your covers and read your comics in one app. Your files stay on your device.", 16, muted, false);
        description.setGravity(Gravity.CENTER);
        description.setLineSpacing(dp(4), 1f);
        content.addView(description);
        gap(content, 27);
        content.addView(button("Create your first library", true, () -> beginFolder(false)), new LinearLayout.LayoutParams(MATCH, WRAP));
        gap(content, 10);
        content.addView(button("Add an existing library", false, () -> beginFolder(true)), new LinearLayout.LayoutParams(MATCH, WRAP));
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
            if (active.listPosition == 0 && active.listTop < 0 && root.getHeight() > 0) {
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
        root.setPadding(dp(22), dp(10), dp(22), 0);
        LinearLayout heading = line();
        TextView wordmark = label("Comic Manager", 29, text, true);
        wordmark.setTypeface(Typeface.create("sans-serif-black", Typeface.NORMAL));
        wordmark.setLetterSpacing(-.045f);
        wordmark.setSingleLine(true);
        wordmark.setEllipsize(TextUtils.TruncateAt.END);
        if (landscape) wordmark.setTextSize(23);
        LinearLayout.LayoutParams brandLayout = landscape ? new LinearLayout.LayoutParams(WRAP, WRAP)
                : new LinearLayout.LayoutParams(0, WRAP, 1);
        if (landscape) brandLayout.rightMargin = dp(14);
        heading.addView(wordmark, brandLayout);
        if (!landscape) {
            heading.addView(button("Settings", false, this::settings));
            root.addView(heading);
            gap(root, 17);
        }

        LinearLayout libraryLine = line();
        View pill = libraryPill();
        libraryLine.addView(pill, new LinearLayout.LayoutParams(WRAP, dp(48)));
        libraryLine.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1));
        if (active != null) {
            TextView manage = button("Manage", false, this::manageLibrary);
            manage.setContentDescription("Manage library");
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(WRAP, WRAP);
            params.leftMargin = dp(10);
            libraryLine.addView(manage, params);
        }
        if (landscape) {
            LinearLayout.LayoutParams settings = new LinearLayout.LayoutParams(WRAP, WRAP);
            settings.leftMargin = dp(8);
            libraryLine.addView(button("Settings", false, this::settings), settings);
            heading.addView(libraryLine, new LinearLayout.LayoutParams(0, WRAP, 1));
            root.addView(heading);
        } else {
            root.addView(libraryLine);
        }
        gap(root, 8);
        if (active != null) {
            String count = loading ? "Scanning storage…" : comics.size() + (comics.size() == 1 ? " comic" : " comics");
            if (unavailable) count += " · Some files are unavailable";
            root.addView(label(count, 13, muted, false));
        }

        if (comics.isEmpty()) {
            showEmpty(loading, unavailable);
        } else {
            showCarousel(comics, landscape);
            gap(root, landscape ? 16 : 26);
            LinearLayout files = line();
            files.addView(label("Comic files", 22, text, true), new LinearLayout.LayoutParams(0, WRAP, 1));
            if (comics.size() > 1) {
                orderButton = button(ordering ? "Done" : "Reorder", false, () -> {
                    ordering = !ordering;
                    orderButton.setText(ordering ? "Done" : "Reorder");
                    comicRows.notifyDataSetChanged();
                });
                files.addView(orderButton);
            }
            root.addView(files);
            gap(root, 8);
        }
        shelfList.addHeaderView(root, null, false);
        comicRows = new ComicRows(comics);
        shelfList.setAdapter(comicRows);
        if (!loading && active != null && !comics.isEmpty() &&
                (active.listPosition > 0 || active.listTop < 0)) {
            int position = Math.min(active.listPosition, comics.size());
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
            if (index >= 0 && index < comics.size() && !ordering) openShelfComic(index);
        });
    }

    private View libraryPill() {
        LinearLayout pill = line();
        pill.setPadding(dp(12), 0, dp(12), 0);
        pill.setBackground(glassRipple(32, false));
        TextView name = label(active == null ? "Your libraries" : active.name, 16, text, true);
        name.setMaxLines(1);
        name.setEllipsize(TextUtils.TruncateAt.END);
        name.setMaxWidth(Math.max(dp(64), Math.min(dp(156),
                getResources().getDisplayMetrics().widthPixels - dp(landscapeShelf() ? 415 : 205))));
        pill.addView(name, new LinearLayout.LayoutParams(WRAP, WRAP));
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

        ComicRows(List<LibraryStore.Comic> entries) { this.entries = entries; }
        @Override public int getCount() { return entries.size(); }
        @Override public LibraryStore.Comic getItem(int position) { return entries.get(position); }
        @Override public long getItemId(int position) { return position; }

        @Override public View getView(int position, View recycled, android.view.ViewGroup parent) {
            ComicRow row = recycled instanceof ComicRow existing ? existing : new ComicRow();
            row.bind(getItem(position), position);
            return row;
        }
    }

    private final class ComicRow extends LinearLayout {
        private final TextView title, format, up, down;
        private final ImageView thumbnail;
        private LibraryStore.Comic boundComic;

        ComicRow() {
            super(MainActivity.this);
            setGravity(Gravity.CENTER_VERTICAL);
            setMinimumHeight(dp(72));
            setPadding(dp(22), dp(8), dp(22), dp(8));

            LinearLayout card = line();
            card.setPadding(dp(14), dp(10), dp(10), dp(10));
            card.setBackground(glass(22, false));
            addView(card, new LinearLayout.LayoutParams(MATCH, WRAP));
            thumbnail = new ImageView(MainActivity.this);
            thumbnail.setScaleType(ImageView.ScaleType.FIT_CENTER);
            thumbnail.setBackground(shape(background, 0, 6));
            thumbnail.setClipToOutline(true);
            thumbnail.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            LinearLayout.LayoutParams cover = new LinearLayout.LayoutParams(dp(44), dp(62));
            cover.rightMargin = dp(12);
            card.addView(thumbnail, cover);
            LinearLayout labels = column();
            title = label("", 16, text, true);
            title.setMaxLines(2);
            title.setEllipsize(TextUtils.TruncateAt.END);
            labels.addView(title);
            gap(labels, 5);
            format = label("", 12, muted, false);
            labels.addView(format);
            card.addView(labels, new LinearLayout.LayoutParams(0, WRAP, 1));
            up = button("↑", false, () -> moveComic((int) getTag(), -1));
            down = button("↓", false, () -> moveComic((int) getTag(), 1));
            card.addView(up, new LinearLayout.LayoutParams(dp(48), dp(48)));
            LinearLayout.LayoutParams last = new LinearLayout.LayoutParams(dp(48), dp(48));
            last.leftMargin = dp(6);
            card.addView(down, last);
        }

        void bind(LibraryStore.Comic comic, int index) {
            setTag(index);
            boundComic = comic;
            thumbnail.setImageDrawable(null);
            refreshCover();
            title.setText(comic.title());
            format.setText(comic.images().isEmpty() ? comic.format().toUpperCase(Locale.ROOT) : "Image folder");
            up.setContentDescription("Move " + comic.title() + " up");
            down.setContentDescription("Move " + comic.title() + " down");
            up.setVisibility(ordering ? VISIBLE : GONE);
            down.setVisibility(ordering ? VISIBLE : GONE);
            up.setEnabled(index > 0);
            down.setEnabled(index + 1 < comics.size());
            up.setAlpha(up.isEnabled() ? 1f : .38f);
            down.setAlpha(down.isEnabled() ? 1f : .38f);
        }

        void refreshCover() {
            Bitmap cover = getCover(boundComic);
            if (cover != null && (!(thumbnail.getDrawable() instanceof BitmapDrawable drawable) ||
                    drawable.getBitmap() != cover)) {
                thumbnail.setImageBitmap(cover);
            }
        }
    }

    private void refreshVisibleThumbnails() {
        if (flow == null || shelfList == null) return;
        for (int i = 0; i < shelfList.getChildCount(); i++) {
            if (shelfList.getChildAt(i) instanceof ComicRow row) row.refreshCover();
        }
    }

    private void moveComic(int index, int direction) {
        int destination = index + direction;
        if (index < 0 || index >= comics.size() || destination < 0 || destination >= comics.size()) return;
        LibraryStore.Comic selected = comics.get(flow.selected());
        List<String> previousOrder = new ArrayList<>(active.order);
        Collections.swap(comics, index, destination);
        active.order.clear();
        for (LibraryStore.Comic comic : comics) active.order.add(LibraryStore.key(comic.uri()));
        if (!save()) {
            active.order.clear();
            active.order.addAll(previousOrder);
            Collections.swap(comics, index, destination);
            return;
        }
        int first = shelfList.getFirstVisiblePosition();
        View firstRow = shelfList.getChildAt(0);
        int top = firstRow == null ? 0 : firstRow.getTop();
        shownSelection = -1;
        flow.jumpTo(comics.indexOf(selected));
        updateSelection();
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
            int carouselHeight = Math.max(dp(132), Math.min(dp(360), viewportHeight - dp(102)));
            split.addView(flow, new LinearLayout.LayoutParams(0, carouselHeight, 1));
            int controlsWidth = Math.max(dp(164), Math.min(dp(270), metrics.getBounds().width() * 34 / 100));
            LinearLayout.LayoutParams panel = new LinearLayout.LayoutParams(controlsWidth, WRAP);
            panel.leftMargin = dp(14);
            split.addView(controls, panel);
            root.addView(split, new LinearLayout.LayoutParams(MATCH, WRAP));
        } else {
            int carouselHeight = Math.max(dp(174), Math.min(dp(390), viewportHeight - dp(312)));
            LinearLayout.LayoutParams carousel = new LinearLayout.LayoutParams(MATCH, carouselHeight);
            root.addView(flow, carousel);
            gap(root, 12);
            root.addView(controls, new LinearLayout.LayoutParams(MATCH, WRAP));
        }
        LinearLayout focus = line();
        focus.setPadding(dp(7), dp(7), dp(7), dp(7));
        focus.setBackground(glass(24, false));
        previous = button("‹", false, () -> flow.animateTo(flow.selected() - 1));
        previous.setContentDescription("Previous comic");
        next = button("›", false, () -> flow.animateTo(flow.selected() + 1));
        next.setContentDescription("Next comic");
        focus.addView(previous, new LinearLayout.LayoutParams(dp(48), dp(48)));
        LinearLayout selection = column();
        selection.setGravity(Gravity.CENTER);
        selection.setPadding(dp(8), 0, dp(8), 0);
        comicTitle = label("", 20, text, true);
        comicTitle.setMaxLines(2);
        comicTitle.setEllipsize(TextUtils.TruncateAt.END);
        comicTitle.setGravity(Gravity.CENTER);
        selection.addView(comicTitle);
        gap(selection, 6);
        comicPosition = label("", 12, muted, false);
        comicPosition.setGravity(Gravity.CENTER);
        selection.addView(comicPosition);
        focus.addView(selection, new LinearLayout.LayoutParams(0, WRAP, 1));
        focus.addView(next, new LinearLayout.LayoutParams(dp(48), dp(48)));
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
        preloadCovers(index);
        comicPosition.setText((index + 1) + " / " + comics.size());
        previous.setEnabled(index > 0);
        previous.setAlpha(index > 0 ? 1f : .38f);
        next.setEnabled(index < comics.size() - 1);
        next.setAlpha(index < comics.size() - 1 ? 1f : .38f);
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
                    preloadCovers(flow.selected());
                }
                refreshVisibleThumbnails();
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
                    if (window != null) window.setBackgroundDrawable(
                            new InsetDrawable(glass(30, true), dp(14), dp(8), dp(14), dp(8)));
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
        ordering = false;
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
        updated.extra.addAll(library.extra);
        updated.hidden.addAll(library.hidden);
        updated.order.addAll(library.order);
        int index = store.libraries.indexOf(library);
        store.libraries.set(index, updated);
        if (save()) {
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
        delete.setTextColor(dark ? 0xffffa9ab : 0xff9b2132);
        panel.addView(delete, new LinearLayout.LayoutParams(MATCH, WRAP));

        ScrollView scroll = new ScrollView(this);
        scroll.addView(panel);
        sheet.setContentView(scroll);
        Window window = sheet.getWindow();
        if (window != null) {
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
                    ordering = false;
                    active = store.libraries.isEmpty() ? null : store.libraries.get(Math.min(index, store.libraries.size() - 1));
                    store.prefs.edit().putString("library", active == null ? "" : active.id).apply();
                    showHome();
                }).show();
    }

    private void settings() {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        LinearLayout panel = column();
        panel.setPadding(dp(22), dp(10), dp(22), dp(14));
        scroll.addView(panel);

        panel.addView(label("Appearance", 18, text, true));
        gap(panel, 8);
        RadioGroup themes = new RadioGroup(this);
        themes.setOrientation(LinearLayout.VERTICAL);
        themes.setPadding(dp(10), dp(4), dp(10), dp(4));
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

        gap(panel, 19);
        panel.addView(label("Reader", 18, text, true));
        gap(panel, 8);
        settingSwitch(panel, "Show page indicator", "Display your page number while reading.", "pageIndicator", true);
        settingSwitch(panel, "Keep screen awake", "Prevent the screen from dimming while a comic is open.", "readerAwake", false);
        settingSwitch(panel, "Resume reading", "Reopen comics at your last-read page.", "readerResume", true);
        settingSwitch(panel, "Double-tap to zoom", "Use two quick taps to zoom in or out.", "readerDoubleTap", true);

        AlertDialog settings = dialog().setTitle("Settings").setView(scroll)
                .setPositiveButton("Done", null).show();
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
            settings.dismiss();
            settings();
        });
    }
    private ColorStateList settingTint() {
        return new ColorStateList(new int[][]{new int[]{android.R.attr.state_checked}, new int[0]},
                new int[]{accent, muted});
    }

    private void settingSwitch(LinearLayout panel, String title, String detail, String key, boolean defaultValue) {
        LinearLayout card = column();
        card.setPadding(dp(14), dp(6), dp(14), dp(12));
        card.setBackground(glass(18, false));
        Switch toggle = new Switch(new ContextThemeWrapper(this,
                dark ? R.style.PanelDialogDark : R.style.PanelDialogLight));
        toggle.setText(title);
        toggle.setTextColor(text);
        toggle.setTextSize(15);
        toggle.setChecked(store.prefs.getBoolean(key, defaultValue));
        toggle.setMinHeight(dp(48));
        toggle.setThumbTintList(settingTint());
        card.addView(toggle, new LinearLayout.LayoutParams(MATCH, WRAP));
        TextView description = label(detail, 13, muted, false);
        card.addView(description, new LinearLayout.LayoutParams(MATCH, WRAP));
        panel.addView(card, new LinearLayout.LayoutParams(MATCH, WRAP));
        gap(panel, 8);
        description.setOnClickListener(view -> toggle.toggle());
        toggle.setOnCheckedChangeListener((button, checked) -> {
            store.prefs.edit().putBoolean(key, checked).apply();
            if (reader == null) return;
            switch (key) {
                case "pageIndicator" -> updatePageBadge(reader.page());
                case "readerAwake" -> reader.setKeepScreenOn(checked);
                case "readerDoubleTap" -> reader.setDoubleTapZoom(checked);
                default -> { }
            }
        });
    }
    private void openComic(LibraryStore.Comic comic) {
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
                    dialog().setTitle("Couldn’t open comic").setMessage(
                            TextUtils.isEmpty(message) ? "The comic could not be decoded." : message)
                            .setPositiveButton("OK", null).show();
                } else showReader(comic, loaded);
            });
        });
    }

    private void showReader(LibraryStore.Comic comic, ComicSource source) {
        systemBars();
        FrameLayout frame = new FrameLayout(this);
        frame.setBackgroundColor(Color.BLACK);
        String progressKey = "page:" + LibraryStore.key(comic.uri());
        int initialPage = store.prefs.getBoolean("readerResume", true) ? store.prefs.getInt(progressKey, 0) : 0;
        totalPages = source.pages.size();

        reader = new ReaderView(this, source, readerWorker, initialPage, new ReaderView.Listener() {
            @Override public void pageChanged(int page) {
                updatePageBadge(page);
                store.prefs.edit().putInt(progressKey, page).apply();
            }

            @Override public void toggleControls() {
                readerControls.setVisibility(readerControls.getVisibility() == View.VISIBLE ? View.GONE : View.VISIBLE);
            }
        });
        reader.setKeepScreenOn(store.prefs.getBoolean("readerAwake", false));
        reader.setDoubleTapZoom(store.prefs.getBoolean("readerDoubleTap", true));
        frame.addView(reader, new FrameLayout.LayoutParams(MATCH, MATCH));

        LinearLayout controls = line();
        controls.setPadding(dp(12), dp(12), dp(12), dp(12));
        controls.setBackground(new GlassSurface(dp(26), 0xf8533955, 0xf32b2031, 0xc3f5d7ef, 0x55855f82));
        TextView back = readerButton("‹", "Back to library", this::closeReader);
        controls.addView(back, new LinearLayout.LayoutParams(dp(48), dp(48)));
        TextView title = label(comic.title(), 15, 0xfff3faf5, true);
        title.setMaxLines(1);
        title.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams titleParams = new LinearLayout.LayoutParams(0, WRAP, 1);
        titleParams.leftMargin = dp(12);
        controls.addView(title, titleParams);
        controls.addView(readerButton("Settings", "Reader settings", this::settings));
        FrameLayout.LayoutParams toolbar = new FrameLayout.LayoutParams(MATCH, WRAP, Gravity.TOP);
        toolbar.setMargins(dp(12), dp(8), dp(12), 0);
        frame.addView(controls, toolbar);
        readerControls = controls;
        readerControls.setVisibility(View.GONE);

        pageBadge = label("", 12, 0xffeff9f3, true);
        pageBadge.setGravity(Gravity.CENTER);
        pageBadge.setPadding(dp(12), dp(7), dp(12), dp(7));
        pageBadge.setBackground(new GlassSurface(dp(22), 0xf1604560, 0xed2a2032, 0xbaf6d4ee, 0x66896181));
        FrameLayout.LayoutParams badge = new FrameLayout.LayoutParams(WRAP, WRAP, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        badge.bottomMargin = dp(19);
        frame.addView(pageBadge, badge);
        frame.setOnApplyWindowInsetsListener((view, insets) -> {
            android.graphics.Insets safe = insets.getInsetsIgnoringVisibility(
                    WindowInsets.Type.displayCutout());
            controls.setPadding(dp(12) + safe.left, dp(12) + safe.top,
                    dp(12) + safe.right, dp(12));
            int bottomMargin = dp(19) + safe.bottom;
            if (badge.bottomMargin != bottomMargin) {
                badge.bottomMargin = bottomMargin;
                pageBadge.setLayoutParams(badge);
            }
            return insets;
        });
        updatePageBadge(reader.page());
        setContentView(frame);
    }

    private TextView readerButton(String name, String description, Runnable action) {
        TextView button = label(name, 14, 0xfff3faf5, true);
        button.setGravity(Gravity.CENTER);
        button.setMinHeight(dp(48));
        button.setPadding(dp(12), 0, dp(12), 0);
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33ffffff),
                new GlassSurface(dp(18), 0x9f9d779d, 0x736a4c68, 0x95f9dcef, 0x50a87da1),
                shape(Color.WHITE, 0, 18)));
        button.setContentDescription(description);
        button.setOnClickListener(view -> action.run());
        return button;
    }

    private void updatePageBadge(int page) {
        if (pageBadge == null) return;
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
        showHome();
    }

    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show();
    }

    @SuppressWarnings("deprecation")
    @Override public void onBackPressed() {
        if (reader != null || isOpening) closeReader();
        else super.onBackPressed();
    }

    @Override protected void onDestroy() {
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
