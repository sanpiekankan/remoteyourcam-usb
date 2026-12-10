package com.remotecam.app;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.*;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Square-cell grid adapter for the camera gallery (喔图-style live feed). */
final class MediaLibraryAdapter extends BaseAdapter {
    interface ThumbnailRequester {
        void request(CameraAlbumItem item);
    }

    private final Context context;
    private final int tileColor, placeholderColor, accentColor, onAccentColor, selectionColor;
    private final List<CameraAlbumItem> items = new ArrayList<>();
    private final Set<String> selectedIds = new HashSet<>();
    private ThumbnailRequester thumbnailRequester;
    private int cellSize;

    MediaLibraryAdapter(Context context) {
        this.context = context;
        tileColor = AppTheme.color(context, R.attr.appTile);
        placeholderColor = AppTheme.color(context, R.attr.appMuted);
        accentColor = AppTheme.color(context, R.attr.appAccent);
        onAccentColor = AppTheme.color(context, R.attr.appOnAccent);
        selectionColor = AppTheme.color(context, R.attr.appSelection);
    }

    /** Explicit square cell size computed from the measured grid width; 0 = let the cell self-measure. */
    void setCellSize(int px) {
        if (cellSize != px) {
            cellSize = px;
            notifyDataSetChanged();
        }
    }

    void setThumbnailRequester(ThumbnailRequester requester) {
        this.thumbnailRequester = requester;
    }

    void replace(List<CameraAlbumItem> newItems) {
        items.clear();
        items.addAll(newItems);
        notifyDataSetChanged();
    }

    void setSelectedIds(Set<String> ids) {
        selectedIds.clear();
        selectedIds.addAll(ids);
        notifyDataSetChanged();
    }

    CameraAlbumItem itemAt(int position) {
        return items.get(position);
    }

    @Override public int getCount() { return items.size(); }
    @Override public CameraAlbumItem getItem(int position) { return items.get(position); }
    @Override public long getItemId(int position) { return items.get(position).id.hashCode(); }

    @Override
    public View getView(int position, View convertView, ViewGroup parent) {
        CellHolder holder;
        if (convertView == null) {
            SquareCell root = new SquareCell(context);
            root.setLayoutParams(new AbsListView.LayoutParams(-1, -2));
            root.setBackgroundColor(tileColor);
            ImageView thumb = new ImageView(context);
            thumb.setScaleType(ImageView.ScaleType.CENTER_CROP);
            root.addView(thumb, new FrameLayout.LayoutParams(-1, -1));

            TextView placeholder = new TextView(context);
            placeholder.setTextColor(placeholderColor);
            placeholder.setTextSize(11);
            placeholder.setGravity(Gravity.CENTER);
            root.addView(placeholder, new FrameLayout.LayoutParams(-1, -1));

            TextView play = new TextView(context);
            play.setText("▶");
            play.setTextSize(30);
            play.setTextColor(0xFFFFFFFF);
            play.setShadowLayer(dp(3), 0, 0, 0xFF000000);
            play.setGravity(Gravity.CENTER);
            root.addView(play, new FrameLayout.LayoutParams(-1, -1));

            TextView badge = new TextView(context);
            badge.setTextSize(9);
            badge.setTypeface(Typeface.DEFAULT_BOLD);
            badge.setPadding(dp(5), dp(2), dp(5), dp(2));
            FrameLayout.LayoutParams badgeParams = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.START);
            badgeParams.setMargins(dp(4), dp(4), 0, 0);
            root.addView(badge, badgeParams);

            TextView check = new TextView(context);
            check.setTextSize(11);
            check.setGravity(Gravity.CENTER);
            check.setTextColor(onAccentColor);
            check.setTypeface(Typeface.DEFAULT_BOLD);
            int checkSize = dp(20);
            FrameLayout.LayoutParams checkParams = new FrameLayout.LayoutParams(checkSize, checkSize, Gravity.TOP | Gravity.END);
            checkParams.setMargins(0, dp(4), dp(4), 0);
            root.addView(check, checkParams);

            TextView name = new TextView(context);
            name.setTextSize(9);
            name.setTextColor(0xFFE4EBF2);
            name.setSingleLine(true);
            name.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            name.setPadding(dp(6), dp(3), dp(6), dp(3));
            name.setBackgroundColor(0xCC000000);
            root.addView(name, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));

            holder = new CellHolder(root, thumb, placeholder, play, badge, check, name);
            root.setTag(holder);
            convertView = root;
        } else holder = (CellHolder) convertView.getTag();

        if (cellSize > 0) {
            AbsListView.LayoutParams current = (AbsListView.LayoutParams) convertView.getLayoutParams();
            if (current == null || current.height != cellSize) {
                convertView.setLayoutParams(new AbsListView.LayoutParams(cellSize, cellSize));
            }
        }

        CameraAlbumItem item = getItem(position);
        holder.play.setVisibility(item.isVideo() ? View.VISIBLE : View.GONE);
        Bitmap bitmap = item.coverBitmap();
        if (bitmap != null && !bitmap.isRecycled()) {
            holder.thumb.setImageBitmap(bitmap);
            holder.placeholder.setText("");
        } else {
            holder.thumb.setImageDrawable(null);
            holder.placeholder.setText(item.badge());
            if (thumbnailRequester != null) thumbnailRequester.request(item);
        }

        int rating = item.photoRating();
        holder.badge.setText(rating > 0 ? item.badge() + " · ★" + rating : item.badge());
        boolean raw = item.hasRaw();
        holder.badge.setBackgroundColor(raw ? (item.hasJpeg() ? 0xFF5D9DFF : 0xFFE7A65A) : accentColor);
        holder.badge.setTextColor(raw ? 0xFF0D1117 : onAccentColor);

        boolean selected = selectedIds.contains(item.id);
        holder.check.setText(selected ? "✓" : "");
        GradientDrawable circle = new GradientDrawable();
        circle.setShape(GradientDrawable.OVAL);
        circle.setColor(selected ? accentColor : 0x55000000);
        if (!selected) circle.setStroke(dp(1), 0x88FFFFFF);
        holder.check.setBackground(circle);
        holder.root.setForeground(selected ? new ColorDrawable(selectionColor) : null);

        CameraMediaEntry cover = item.cover();
        String time = cover == null ? "" : cover.timeLabel();
        holder.name.setText(item.title() + (time.isEmpty() ? "" : "  " + time));
        return convertView;
    }

    private int dp(int value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }

    /** Cell that measures itself as a square based on the grid column width. */
    private static final class SquareCell extends FrameLayout {
        SquareCell(Context context) {
            super(context);
        }

        @Override protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            super.onMeasure(widthMeasureSpec, widthMeasureSpec);
        }
    }

    private record CellHolder(FrameLayout root, ImageView thumb, TextView placeholder, TextView play,
                              TextView badge, TextView check, TextView name) { }
}
