package com.remotecam.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.res.Configuration;
import android.view.Gravity;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

final class MediaLibraryFilterDialog {
    private static final String[] TYPES = {"全部媒体", "仅照片", "仅视频"};
    private static final String[] STARS = {"全部星标", "5 星", "4 星", "3 星", "2 星", "1 星",
            "未评级", "已拒绝", "星标未知"};
    private static final String[] ORDERS = {"拍摄时间 · 最新优先", "拍摄时间 · 最早优先", "星标 · 高到低", "星标 · 低到高"};
    private static final DateTimeFormatter DATE_LABEL = DateTimeFormatter.ofPattern("yyyy 年 MM 月 dd 日");

    private final Activity activity;
    private final Map<LocalDate, Integer> dates;
    private final int undated;
    private final boolean canReadRatings;
    private final boolean loading;
    private final Consumer<MediaLibraryFilter> onApply;
    private MediaLibraryFilter draft;
    private Button type, day, stars, order;

    MediaLibraryFilterDialog(Activity activity, MediaLibraryFilter selected, Map<LocalDate, Integer> dates,
                             int undated, boolean canReadRatings, boolean loading, Consumer<MediaLibraryFilter> onApply) {
        this.activity = activity;
        this.draft = selected;
        this.dates = dates;
        this.undated = undated;
        this.canReadRatings = canReadRatings;
        this.loading = loading;
        this.onApply = onApply;
    }

    void show() {
        LinearLayout form = new LinearLayout(activity);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(20), dp(6), dp(20), dp(10));
        type = field(form, "媒体类型", () -> choose("媒体类型", TYPES, draft.type().ordinal(), selected -> {
            MediaLibraryFilter.Type value = MediaLibraryFilter.Type.values()[selected];
            boolean video = value == MediaLibraryFilter.Type.VIDEO;
            boolean starSort = draft.sort() == MediaLibraryFilter.Sort.STARS_ASC
                    || draft.sort() == MediaLibraryFilter.Sort.STARS_DESC;
            draft = new MediaLibraryFilter(value, draft.days(), draft.unknownDay(),
                    video ? MediaLibraryFilter.Star.ALL : draft.stars(),
                    video && starSort ? MediaLibraryFilter.Sort.NEWEST : draft.sort());
        }));
        day = field(form, "拍摄日期", this::chooseDates);
        stars = field(form, "照片星标", () -> choose("照片星标", STARS, draft.stars().ordinal(),
                selected -> draft = new MediaLibraryFilter(draft.type(), draft.days(), draft.unknownDay(),
                        MediaLibraryFilter.Star.values()[selected], draft.sort())));
        order = field(form, "排序方式", () -> {
            String[] options = draft.type() == MediaLibraryFilter.Type.VIDEO
                    ? new String[]{ORDERS[0], ORDERS[1]} : ORDERS;
            choose("排序方式", options, draft.sort().ordinal(),
                    selected -> draft = new MediaLibraryFilter(draft.type(), draft.days(), draft.unknownDay(),
                            draft.stars(), MediaLibraryFilter.Sort.values()[selected]));
        });
        if (loading) hint(form, "媒体还在加载，日期选项会随列表更新。");
        if (!canReadRatings) hint(form, "当前相机不支持分段读取，无法读取尚未缓存的照片星标。");
        updateFields();
        ScrollView scroll = new ScrollView(activity);
        scroll.addView(form);
        AlertDialog dialog = new AlertDialog.Builder(activity)
                .setTitle("筛选与排序").setView(scroll)
                .setNegativeButton("取消", null)
                .setNeutralButton("重置", null)
                .setPositiveButton("应用", (d, which) -> onApply.accept(draft))
                .create();
        dialog.show();
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> {
            draft = MediaLibraryFilter.DEFAULT;
            updateFields();
        });
        Window window = dialog.getWindow();
        if (window != null && activity.getResources().getConfiguration().orientation == Configuration.ORIENTATION_PORTRAIT) {
            window.setGravity(Gravity.BOTTOM);
            window.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        }
    }

    private void updateFields() {
        type.setText(TYPES[draft.type().ordinal()]);
        int selectedDates = draft.days().size() + (draft.unknownDay() ? 1 : 0);
        day.setText(selectedDates == 0 ? "全部日期" : selectedDates + " 个日期");
        stars.setText(STARS[draft.stars().ordinal()]);
        stars.setEnabled(draft.type() != MediaLibraryFilter.Type.VIDEO);
        order.setText(ORDERS[draft.sort().ordinal()]);
    }

    private void choose(String title, String[] choices, int current, Consumer<Integer> accept) {
        new AlertDialog.Builder(activity).setTitle(title)
                .setSingleChoiceItems(choices, current, (dialog, which) -> {
                    accept.accept(which);
                    updateFields();
                    dialog.dismiss();
                })
                .setNegativeButton("取消", null).show();
    }

    private void chooseDates() {
        List<LocalDate> ordered = new ArrayList<>(dates.keySet());
        ordered.sort(java.util.Comparator.reverseOrder());
        boolean hasUndated = undated > 0;
        if (ordered.isEmpty() && !hasUndated) {
            new AlertDialog.Builder(activity).setTitle("拍摄日期")
                    .setMessage(loading ? "正在读取媒体，请稍后再试。" : "当前存储范围暂无媒体日期。")
                    .setPositiveButton("知道了", null).show();
            return;
        }
        String[] choices = new String[ordered.size() + (hasUndated ? 1 : 0)];
        boolean[] checked = new boolean[choices.length];
        for (int i = 0; i < ordered.size(); i++) {
            LocalDate date = ordered.get(i);
            choices[i] = DATE_LABEL.format(date) + " · " + dates.get(date) + " 项";
            checked[i] = draft.days().contains(date);
        }
        if (hasUndated) {
            choices[ordered.size()] = "未知日期 · " + undated + " 项";
            checked[ordered.size()] = draft.unknownDay();
        }
        new AlertDialog.Builder(activity).setTitle("选择拍摄日期（可多选）")
                .setMultiChoiceItems(choices, checked, (dialog, which, selected) -> checked[which] = selected)
                .setNeutralButton("全部日期", (dialog, which) -> setDates(Set.of(), false))
                .setNegativeButton("取消", null)
                .setPositiveButton("确定", (dialog, which) -> {
                    Set<LocalDate> selected = new HashSet<>();
                    for (int i = 0; i < ordered.size(); i++) if (checked[i]) selected.add(ordered.get(i));
                    setDates(selected, hasUndated && checked[ordered.size()]);
                }).show();
    }

    private void setDates(Set<LocalDate> dates, boolean unknown) {
        draft = new MediaLibraryFilter(draft.type(), dates, unknown, draft.stars(), draft.sort());
        updateFields();
    }

    private Button field(LinearLayout form, String label, Runnable click) {
        hint(form, label);
        Button field = new Button(activity);
        field.setAllCaps(false);
        field.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        field.setMinHeight(dp(48));
        field.setOnClickListener(v -> click.run());
        form.addView(field, new LinearLayout.LayoutParams(-1, -2));
        return field;
    }

    private void hint(LinearLayout form, String value) {
        TextView label = new TextView(activity);
        label.setText(value);
        form.addView(label, new LinearLayout.LayoutParams(-1, -2));
    }

    private int dp(int value) {
        return Math.round(value * activity.getResources().getDisplayMetrics().density);
    }
}
