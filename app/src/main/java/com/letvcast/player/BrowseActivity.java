package com.letvcast.player;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;

/**
 * 文件浏览界面（SMB / WebDAV / 本地 U 盘 通用）
 *
 * mode: 0 = SMB, 1 = WebDAV, 2 = 本地（U 盘 / SD 卡，走 LocalClient）
 */
public class BrowseActivity extends Activity {

    @Override
    protected void attachBaseContext(Context base) {
        super.attachBaseContext(Theme.wrap(base));
    }

    private ListView listView;
    private TextView pathView;
    private TextView emptyView;
    private LinearLayout headerBar;

    private int mode = 0; // 0=SMB, 1=WebDAV, 2=本地(U盘)
    private String host, share, user, pass;
    private String currentPath = "";
    /** 本地模式的卷根目录（"返回上级"到这里就退出，不会爬到 / ） */
    private String localRoot = "";
    private String localLabel = "";

    private SmbClient smbClient;
    private WebDavClient webdavClient;

    private List<FileItem> items = new ArrayList<>();
    private ItemAdapter adapter;
    private int loadRequestId = 0; // 用于丢弃过期目录加载结果，避免快速切换时乱序
    /**
     * 每个目录上次停留的行号。进子目录时记下父目录的选中行，返回时恢复，
     * 否则 listView.setSelection(0) 会把列表拉回顶部（v1.50 修复）。
     */
    private final java.util.HashMap<String, int[]> posMemo = new java.util.HashMap<>();
    private TextView sortView;
    private TextView searchView;
    private boolean searching = false;
    private String searchKeyword = "";
    /** 搜索来源目录与结果快照：进子目录后返回能恢复搜索列表 */
    private String searchSourcePath = "";
    private List<FileItem> searchSnapshot = null;
    private String searchChildPath = null;
    /** 目录内存缓存（进程级）：进文件夹/返回上级先秒显缓存，后台再刷新（SWR） */
    private static class DirCacheEntry {
        List<FileItem> items;
        long at;
    }
    private static final java.util.LinkedHashMap<String, DirCacheEntry> DIR_CACHE =
            new java.util.LinkedHashMap<String, DirCacheEntry>(64, 0.75f, true);
    private static final int DIR_CACHE_MAX = 64;

    private String cacheKey(String path) {
        return mode + "|" + host + "|" + share + "|" + user + "|" + (path == null ? "" : path);
    }

    private List<FileItem> cacheGet(String path) {
        synchronized (DIR_CACHE) {
            DirCacheEntry e = DIR_CACHE.get(cacheKey(path));
            return e == null ? null : new ArrayList<FileItem>(e.items);
        }
    }

    private void cachePut(String path, List<FileItem> list) {
        if (list == null) return;
        synchronized (DIR_CACHE) {
            DirCacheEntry e = new DirCacheEntry();
            e.items = new ArrayList<FileItem>(list);
            e.at = System.currentTimeMillis();
            DIR_CACHE.put(cacheKey(path), e);
            while (DIR_CACHE.size() > DIR_CACHE_MAX) {
                java.util.Iterator<String> it = DIR_CACHE.keySet().iterator();
                if (!it.hasNext()) break;
                it.next();
                it.remove();
            }
        }
    }

    private static boolean sameItems(List<FileItem> a, List<FileItem> b) {
        if (a == b) return true;
        if (a == null || b == null || a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++) {
            FileItem x = a.get(i), y = b.get(i);
            if (x.isDirectory != y.isDirectory || x.size != y.size) return false;
            if (!eqStr(x.name, y.name) || !eqStr(x.path, y.path)
                    || !eqStr(x.modified, y.modified)) return false;
        }
        return true;
    }

    private static boolean eqStr(String a, String b) {
        return a == null ? b == null : a.equals(b);
    }

    /** 本地路径 canonical 化（解析符号链接/..），失败退回 absolute */
    private static String canonical(String path) {
        if (path == null) return "";
        try {
            return new java.io.File(path).getCanonicalPath();
        } catch (Throwable t) {
            return new java.io.File(path).getAbsolutePath();
        }
    }

    /** canonical 后是否在卷根内（按路径段判断，/mnt/usb2 不冒充 /mnt/usb） */
    private boolean isUnderLocalRoot(String path) {
        if (mode != 2) return true;
        if (localRoot == null || localRoot.isEmpty()) return false;
        String root = canonical(localRoot);
        String p = canonical(path);
        return p.equals(root) || p.startsWith(root + "/");
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_browse);

        listView = (ListView) findViewById(R.id.list_view);
        pathView = (TextView) findViewById(R.id.path_view);
        emptyView = (TextView) findViewById(R.id.empty_view);
        headerBar = (LinearLayout) findViewById(R.id.header_bar);
        sortView = (TextView) findViewById(R.id.sort_view);
        searchView = (TextView) findViewById(R.id.search_view);
        findViewById(R.id.up_view).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                goParent();
            }
        });
        sortView.setText("排序：" + Config.sortLabel(this));
        sortView.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showSortDialog();
            }
        });
        searchView.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showSearchDialog();
            }
        });

        mode = getIntent().getIntExtra("mode", 0);
        host = getIntent().getStringExtra("host");
        share = getIntent().getStringExtra("share");
        user = getIntent().getStringExtra("user");
        pass = getIntent().getStringExtra("pass");
        currentPath = getIntent().getStringExtra("path");
        if (currentPath == null) currentPath = "";

        if (mode == 0) {
            smbClient = new SmbClient(host, share, user, pass);
        } else if (mode == 1) {
            webdavClient = new WebDavClient(host, user, pass);
        } else {
            localRoot = getIntent().getStringExtra("local_root");
            if (localRoot == null) localRoot = "";
            localLabel = getIntent().getStringExtra("local_label");
            if (localLabel == null || localLabel.isEmpty()) localLabel = "U 盘";
            localRoot = canonical(localRoot);
            currentPath = canonical(currentPath);
            if (currentPath.isEmpty() || !isUnderLocalRoot(currentPath)) {
                currentPath = localRoot;
            }
            LogBus.mark("BROWSE", "local root=" + localRoot + " path=" + currentPath);
        }

        adapter = new ItemAdapter();
        listView.setAdapter(adapter);

        // 电视遥控器导航（标准 TV 方案）：
        // - setItemsCanFocus(false)：item 不抢焦点，保证「按确定键」能正常触发 onItemClick
        // - 方向键移动时 ListView 会给选中行 state_selected，行背景（list_item_bg.xml）
        //   自己画蓝色描边高亮，比满屏色块更像卡片
        listView.setItemsCanFocus(false);
        listView.setFocusable(true);
        listView.setFocusableInTouchMode(false);
        listView.setSelector(new android.graphics.drawable.ColorDrawable(0x00000000));
        listView.setDrawSelectorOnTop(false);
        // 延迟 requestFocus，确保 ListView 完成 attach 后再抢焦点
        listView.post(new Runnable() {
            @Override
            public void run() {
                listView.requestFocus();
            }
        });

        // 本地文件/文件夹：长按（或菜单键）删除，带确认
        listView.setLongClickable(true);
        listView.setOnItemLongClickListener(new AdapterView.OnItemLongClickListener() {
            @Override
            public boolean onItemLongClick(AdapterView<?> parent, View view,
                                           int position, long id) {
                if (mode != 2) return false;
                if (position < 0 || position >= items.size()) return true;
                confirmDeleteLocal(items.get(position));
                return true;
            }
        });
        listView.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            @Override
            public void onItemClick(AdapterView<?> parent, View view, int position, long id) {
                if (position < 0 || position >= items.size()) return;
                FileItem item = items.get(position);
                BrowseActivity.this.onItemClick(item, position);
            }
        });

        // headerBar 只用于「点击返回上级」，不抢遥控器焦点
        headerBar.setFocusable(false);
        headerBar.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                goParent();
            }
        });

        loadDir(currentPath);
    }

    @Override
    protected void onResume() {
        super.onResume();
    }

    @Override
    public boolean onKeyDown(int keyCode, android.view.KeyEvent event) {
        if (mode == 2 && (keyCode == android.view.KeyEvent.KEYCODE_MENU
                || keyCode == android.view.KeyEvent.KEYCODE_DEL
                || keyCode == android.view.KeyEvent.KEYCODE_FORWARD_DEL)) {
            int pos = listView == null ? -1 : listView.getSelectedItemPosition();
            if (pos >= 0 && pos < items.size()) {
                confirmDeleteLocal(items.get(pos));
                return true;
            }
        }
        return super.onKeyDown(keyCode, event);
    }

    private void confirmDeleteLocal(final FileItem item) {
        if (item == null || item.path == null) return;
        String canon = canonical(item.path);
        if (!isUnderLocalRoot(canon) || canon.equals(canonical(localRoot))) {
            Toast.makeText(this, "这个位置不能删除", Toast.LENGTH_SHORT).show();
            return;
        }
        new android.app.AlertDialog.Builder(this)
                .setTitle("删除" + (item.isDirectory ? "文件夹" : "文件") + "？")
                .setMessage(item.name + (item.isDirectory
                        ? "\n文件夹里的所有内容会一起删掉，不可恢复。"
                        : "\n删掉不可恢复。"))
                .setNegativeButton("取消", null)
                .setPositiveButton("删除", new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface d, int w) {
                        deleteLocal(item);
                    }
                })
                .show();
    }

    private void deleteLocal(final FileItem item) {
        new Thread(new Runnable() {
            @Override
            public void run() {
                final boolean ok = deleteRecursive(new java.io.File(item.path));
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        Toast.makeText(BrowseActivity.this,
                                ok ? "已删除：" + item.name : "删除失败：" + item.name,
                                Toast.LENGTH_SHORT).show();
                        LogBus.mark("BROWSE", "delete local " + item.path + " ok=" + ok);
                        searching = false;
                        loadDir(currentPath);
                    }
                });
            }
        }).start();
    }

    private static boolean deleteRecursive(java.io.File f) {
        if (f == null || !f.exists()) return false;
        if (f.isDirectory()) {
            java.io.File[] kids = f.listFiles();
            if (kids != null) {
                for (java.io.File k : kids) deleteRecursive(k);
            }
        }
        return f.delete();
    }

    private void onItemClick(FileItem item, int position) {
        if (item.isDirectory) {
            if (mode == 2 && !isUnderLocalRoot(item.path)) {
                Toast.makeText(this, "该目录在 U 盘之外，已拒绝打开", Toast.LENGTH_SHORT).show();
                return;
            }
            // 记住当前目录停在哪个文件夹上、第几行、离列表顶部多少像素，
            // 返回时原样还原（搜索结果的行号不算，那是另一个列表）
            if (!searching) {
                rememberRow(position);
            } else {
                // 从搜索结果进子目录：存快照，返回时恢复搜索列表
                searchSnapshot = new ArrayList<FileItem>(items);
                searchChildPath = item.path;
                searching = false;
            }
            // item.path 已经是服务端返回的正确相对路径，直接用，避免手动拼接出错
            loadDir(item.path);
        } else if (mode == 2 && !isUnderLocalRoot(item.path)) {
            Toast.makeText(this, "该文件在 U 盘之外，已拒绝打开", Toast.LENGTH_SHORT).show();
        } else if (isVideo(item.name)) {
            playVideo(item);
        } else if (isImage(item.name)) {
            viewImage(item);
        } else {
            Toast.makeText(this, "无法预览此文件类型", Toast.LENGTH_SHORT).show();
        }
    }

    /** 排序：文件夹永远在前，其余按用户选择（名称/日期/大小，升降序） */
    private void sortItems(List<FileItem> list) {
        if (list == null || list.size() < 2) return;
        final int key = Config.getSortKey(this);
        final boolean desc = Config.isSortDesc(this);
        // decorate-sort：小写名/日期每项只算一次，比较器里不再反复解析（大目录卡顿源头之一）
        final java.util.HashMap<FileItem, String> nameKeys =
                new java.util.HashMap<FileItem, String>();
        final java.util.HashMap<FileItem, Long> dateKeys =
                new java.util.HashMap<FileItem, Long>();
        for (FileItem f : list) {
            if (key == Config.SORT_DATE) {
                dateKeys.put(f, parseDate(f.modified));
            } else if (key != Config.SORT_SIZE) {
                nameKeys.put(f, f.name == null ? "" : f.name.toLowerCase(java.util.Locale.ROOT));
            }
        }
        java.util.Collections.sort(list, new java.util.Comparator<FileItem>() {
            @Override
            public int compare(FileItem a, FileItem b) {
                if (a.isDirectory != b.isDirectory) return a.isDirectory ? -1 : 1;
                int r;
                if (key == Config.SORT_DATE) {
                    r = compareLong(dateKeys.get(a), dateKeys.get(b));
                } else if (key == Config.SORT_SIZE) {
                    r = compareLong(a.size, b.size);
                } else {
                    String na = nameKeys.get(a);
                    String nb = nameKeys.get(b);
                    r = (na == null ? "" : na).compareTo(nb == null ? "" : nb);
                }
                return desc ? -r : r;
            }
        });
    }

    /** 长整型比较手写：库里的现成方法是 API19 才有的，老电视 API18 会崩 */
    private static int compareLong(long a, long b) {
        return a < b ? -1 : (a > b ? 1 : 0);
    }

    private static int compareLong(Long a, Long b) {
        return compareLong(a == null ? 0L : a.longValue(), b == null ? 0L : b.longValue());
    }

    /** 解析日期字符串（WebDAV 是 RFC1123，SMB 常见 yyyy-MM-dd HH:mm），解析不了给 0 */
    private static long parseDate(String s) {
        if (s == null || s.trim().isEmpty()) return 0L;
        String[] patterns = {"EEE, dd MMM yyyy HH:mm:ss zzz", "yyyy-MM-dd HH:mm:ss", "yyyy-MM-dd HH:mm"};
        for (String p : patterns) {
            try {
                java.text.SimpleDateFormat f = new java.text.SimpleDateFormat(p, java.util.Locale.US);
                java.util.Date d = f.parse(s.trim());
                if (d != null) return d.getTime();
            } catch (Exception ignored) {
            }
        }
        return 0L;
    }

    private void showSortDialog() {
        LinearLayout root = Ui.column(this);
        root.addView(Ui.title(this, "排序方式"));
        root.addView(Ui.subtitle(this, "设置一次，所有目录都按这个顺序"));

        final Dialog dialog = Ui.dialog(this, root, 0.4);

        final String[] labels = {"名称 升序", "名称 降序", "日期 升序", "日期 降序", "大小 升序", "大小 降序"};
        Ui.gap(this, root, 16);
        final TextView[] first = new TextView[1];
        for (int i = 0; i < labels.length; i++) {
            final int which = i;
            TextView item = Ui.action(this, labels[i], false);
            item.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    int key = which / 2;
                    boolean desc = (which % 2) == 1;
                    Config.setSort(BrowseActivity.this, key, desc);
                    sortView.setText("排序：" + Config.sortLabel(BrowseActivity.this));
                    sortItems(items);
                    adapter.notifyDataSetChanged();
                    dialog.dismiss();
                }
            });
            root.addView(item);
            if (i == 0) first[0] = item;
            Ui.gap(this, root, 8);
        }

        TextView cancel = Ui.ghost(this, "取消");
        cancel.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
            }
        });
        root.addView(cancel);

        dialog.show();
        Ui.relayout(this, dialog, 0.4);
        if (first[0] != null) first[0].requestFocus();
    }

    private void showSearchDialog() {
        LinearLayout root = Ui.column(this);
        root.addView(Ui.title(this, "搜索文件"));
        root.addView(Ui.subtitle(this, "递归查找文件名"));

        final Dialog dialog = Ui.dialog(this, root, 0.46);

        final EditText input = Ui.input(this, "输入文件名关键字");
        input.setText(searchKeyword);
        Ui.gap(this, root, 16);
        root.addView(input);

        TextView go = Ui.primary(this, "搜索");
        go.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                searchKeyword = input.getText().toString().trim();
                dialog.dismiss();
                if (!searchKeyword.isEmpty()) doSearch(searchKeyword);
            }
        });
        TextView clear = Ui.ghost(this, "清除");
        clear.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                searching = false;
                searchKeyword = "";
                searchSnapshot = null;
                searchChildPath = null;
                dialog.dismiss();
                loadDir(searchSourcePath == null ? currentPath : searchSourcePath);
            }
        });
        TextView cancel = Ui.ghost(this, "取消");
        cancel.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
            }
        });

        Ui.gap(this, root, 18);
        root.addView(Ui.row(this, clear, go, 12));
        Ui.gap(this, root, 10);
        root.addView(cancel);

        dialog.show();
        Ui.relayout(this, dialog, 0.46);
        input.requestFocus();
    }

    /** 递归搜索当前目录（最多 4 层 / 500 个条目，避免把网盘刷爆） */
    private void doSearch(final String keyword) {
        if (!searching) searchSourcePath = currentPath == null ? "" : currentPath;
        searching = true;
        emptyView.setText("搜索中…");
        emptyView.setVisibility(View.VISIBLE);
        final int requestId = ++loadRequestId;
        new Thread(new Runnable() {
            @Override
            public void run() {
                java.util.List<FileItem> found = new ArrayList<>();
                java.util.ArrayDeque<String> queue = new java.util.ArrayDeque<>();
                java.util.HashMap<String, Integer> depth = new java.util.HashMap<>();
                queue.add(currentPath == null ? "" : currentPath);
                depth.put(currentPath == null ? "" : currentPath, 0);
                int scanned = 0;
                String kw = keyword.toLowerCase(java.util.Locale.ROOT);
                try {
                    while (!queue.isEmpty() && scanned < 500 && found.size() < 200) {
                        String dir = queue.poll();
                        int d = depth.containsKey(dir) ? depth.get(dir) : 0;
                        List<FileItem> list = cacheGet(dir);
                        if (list == null) {
                            list = listDir(dir);
                            if (list != null) cachePut(dir, list);
                        }
                        if (list == null) continue;
                        for (FileItem f : list) {
                            scanned++;
                            if (f.name != null && f.name.toLowerCase(java.util.Locale.ROOT).contains(kw)) {
                                found.add(f);
                            }
                            if (f.isDirectory && d < 3
                                    && (mode != 2 || isUnderLocalRoot(f.path))) {
                                queue.add(f.path);
                                depth.put(f.path, d + 1);
                            }
                        }
                    }
                    final List<FileItem> result = found;
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            if (requestId != loadRequestId || isFinishing()) return;
                            sortItems(result);
                            items = result;
                            adapter.notifyDataSetChanged();
                            listView.setSelection(0);
                            pathView.setText("搜索：" + keyword + "  (" + result.size() + " 项)");
                            if (result.isEmpty()) {
                                emptyView.setText("没有找到匹配的文件");
                                emptyView.setVisibility(View.VISIBLE);
                            } else {
                                emptyView.setVisibility(View.GONE);
                            }
                        }
                    });
                } catch (final Exception e) {
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            if (requestId != loadRequestId || isFinishing()) return;
                            emptyView.setText("搜索失败：" + e.getMessage());
                            emptyView.setVisibility(View.VISIBLE);
                        }
                    });
                }
            }
        }).start();
    }

    @Override
    protected void onDestroy() {
        loadRequestId++; // 取消在途目录/搜索回调
        try {
        } catch (Throwable ignored) {
        }
        // 释放 SMB 会话（SMB2 是一条长连接，别等 GC）
        if (smbClient != null) {
            try {
                smbClient.close();
            } catch (Throwable ignored) {
            }
        }
        if (webdavClient != null) {
            try {
                webdavClient.close();
            } catch (Throwable ignored) {
            }
        }
        super.onDestroy();
    }

    /** 统一列目录入口（SMB / WebDAV / 本地） */
    private List<FileItem> listDir(String dir) throws Exception {
        if (mode == 0) return smbClient.list(dir);
        if (mode == 1) return webdavClient.list(dir);
        return LocalClient.list(dir);
    }

    /** 顶部路径显示：本地模式显示「卷名 / 相对路径」 */
    private String displayPath(String path) {
        if (mode != 2) return (path == null || path.isEmpty()) ? "/" : path;
        if (path == null || path.isEmpty()) return localLabel;
        if (!localRoot.isEmpty() && (path.equals(localRoot) || path.startsWith(localRoot + "/"))) {
            String rel = path.substring(localRoot.length());
            if (rel.isEmpty()) return localLabel;
            return localLabel + rel;
        }
        return path;
    }

    private static String dirKey(String path) {
        return path == null ? "" : path;
    }

    /** 记录当前目录里被点中的行，以及这一行相对列表上边框的偏移（= 原画面的滚动位置） */
    private void rememberRow(int position) {
        int off = 0;
        try {
            int first = listView.getFirstVisiblePosition();
            View row = listView.getChildAt(position - first);
            // getTop() 含列表自身的 paddingTop（12dp），setSelectionFromTop 的 y 不含，要减掉
            if (row != null) off = row.getTop() - listView.getPaddingTop();
        } catch (Throwable ignored) {
        }
        posMemo.put(dirKey(currentPath), new int[]{position, off});
    }

    /**
     * 列表数据换过之后还原滚动位置。
     * 只用 setSelection(pos) 会把这一行顶到最上面，画面还是会"跳"；
     * 用 setSelectionFromTop(pos, 原来的 y) 能把返回后的画面还原成离开前一模一样。
     * 数据刚 notifyDataSetChanged() 时 setSelection 偶尔会被随后的 layout 覆盖，所以再 post 一次纠正。
     */
    private void restoreSelection(String path) {
        final int[] saved = posMemo.get(dirKey(path));
        final int pos;
        final int off;
        if (saved == null) {
            pos = 0;
            off = 0;
        } else {
            pos = saved[0];
            off = saved[1];
        }
        applySelection(pos, off);
        listView.post(new Runnable() {
            @Override
            public void run() {
                if (isFinishing() || items.isEmpty()) return;
                applySelection(pos, off);
                listView.requestFocus();
            }
        });
    }

    private void applySelection(int pos, int off) {
        int p = pos;
        if (p >= items.size()) p = items.size() - 1;
        if (p < 0) p = 0;
        int y = off;
        if (y < 0) y = 0;
        try {
            listView.setSelectionFromTop(p, y);
        } catch (Throwable t) {
            listView.setSelection(p);
        }
    }

    /**
     * 加载目录（stale-while-revalidate）：
     * 有缓存先立即显示缓存（进文件夹/返回上级不卡），后台刷新回来数据变了才更新且不打乱选中行；
     * 无缓存显示加载中；失败回滚到上一目录（有缓存则保留缓存并提示刷新失败）。
     */
    private void loadDir(final String path) {
        final String prevPath = currentPath;
        final List<FileItem> prevItems = items;
        final String target = (mode == 2) ? canonical(path) : path;
        if (mode == 2 && !isUnderLocalRoot(target)) {
            Toast.makeText(this, "该目录在 U 盘之外，已拒绝打开", Toast.LENGTH_SHORT).show();
            return;
        }
        currentPath = target;
        final List<FileItem> cached = cacheGet(target);
        final boolean hasCache = cached != null;
        if (hasCache) {
            sortItems(cached);
            items = cached;
            adapter.notifyDataSetChanged();
            restoreSelection(target);
            emptyView.setVisibility(cached.isEmpty() ? View.VISIBLE : View.GONE);
            if (cached.isEmpty()) emptyView.setText(R.string.empty_dir);
            pathView.setText(displayPath(target) + "  ·  刷新中…");
        } else {
            items = new ArrayList<FileItem>();
            adapter.notifyDataSetChanged();
            pathView.setText(displayPath(target));
            emptyView.setText("加载中…");
            emptyView.setVisibility(View.VISIBLE);
        }

        final int requestId = ++loadRequestId;
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    List<FileItem> raw = listDir(target);
                    final List<FileItem> result = raw == null
                            ? new ArrayList<FileItem>() : raw;
                    sortItems(result);
                    cachePut(target, result);
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            if (requestId != loadRequestId || isFinishing()) return;
                            pathView.setText(displayPath(target));
                            if (hasCache && sameItems(items, result)) {
                                return; // 数据没变，不重刷列表、不打乱选中行
                            }
                            if (hasCache) {
                                // 保留当前选中行/滚动位置再换数据
                                int sel = listView.getSelectedItemPosition();
                                int first = listView.getFirstVisiblePosition();
                                View row = listView.getChildAt(sel - first);
                                int off = row == null ? 0
                                        : row.getTop() - listView.getPaddingTop();
                                items = result;
                                adapter.notifyDataSetChanged();
                                applySelection(sel < 0 ? first : sel, off);
                            } else {
                                items = result;
                                adapter.notifyDataSetChanged();
                                restoreSelection(target);
                            }
                            if (result.isEmpty()) {
                                emptyView.setText(R.string.empty_dir);
                                emptyView.setVisibility(View.VISIBLE);
                            } else {
                                emptyView.setVisibility(View.GONE);
                            }
                        }
                    });
                } catch (final Exception e) {
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            if (requestId != loadRequestId || isFinishing()) return;
                            if (hasCache) {
                                pathView.setText(displayPath(target) + "  ·  刷新失败，显示缓存");
                                Toast.makeText(BrowseActivity.this,
                                        "刷新失败：" + e.getMessage(), Toast.LENGTH_SHORT).show();
                                return;
                            }
                            // 回滚：路径与列表一起回到上一目录，不留错位状态
                            currentPath = prevPath;
                            items = prevItems == null
                                    ? new ArrayList<FileItem>() : prevItems;
                            adapter.notifyDataSetChanged();
                            pathView.setText(displayPath(prevPath));
                            if (items.isEmpty()) {
                                emptyView.setText("加载失败：" + e.getMessage());
                                emptyView.setVisibility(View.VISIBLE);
                            } else {
                                emptyView.setVisibility(View.GONE);
                                Toast.makeText(BrowseActivity.this,
                                        "加载失败：" + e.getMessage(), Toast.LENGTH_LONG).show();
                            }
                        }
                    });
                }
            }
        }).start();
    }

    /**
     * 回到主界面：显式拉起 MainActivity 而不是只 finish()。
     * 这样即使主界面在后台被系统回收，也一定是回到「我的服务器」列表，
     * 而不是把整个应用退出掉（v1.28 修复）。
     */
    private void goHome() {
        try {
            Intent intent = new Intent(this, MainActivity.class);
            intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            startActivity(intent);
        } catch (Throwable t) {
            LogBus.mark("BROWSE", "goHome failed: " + t);
        }
        finish();
    }

    /** 从搜索结果进的子目录返回时恢复搜索列表；恢复了返回 true */
    private boolean restoreSearchIfNeeded() {
        if (searchSnapshot == null || searchChildPath == null) return false;
        if (!eqStr(currentPath, searchChildPath)
                && !(mode == 2 && eqStr(canonical(currentPath), canonical(searchChildPath)))) {
            return false;
        }
        searching = true;
        items = searchSnapshot;
        searchSnapshot = null;
        searchChildPath = null;
        adapter.notifyDataSetChanged();
        listView.setSelection(0);
        pathView.setText("搜索：" + searchKeyword + "  (" + items.size() + " 项)");
        emptyView.setVisibility(items.isEmpty() ? View.VISIBLE : View.GONE);
        if (items.isEmpty()) emptyView.setText("没有找到匹配的文件");
        return true;
    }

    private void goParent() {
        if (restoreSearchIfNeeded()) return;
        if (mode == 2) {
            // 本地模式：到卷根就回主界面，不再往上爬到整个文件系统
            String cur = canonical(currentPath);
            if (cur.equals(canonical(localRoot)) || !isUnderLocalRoot(cur)) {
                goHome();
                return;
            }
            int cut = cur.lastIndexOf('/');
            String parent = cut > 0 ? cur.substring(0, cut) : localRoot;
            if (!isUnderLocalRoot(parent)) parent = localRoot;
            loadDir(parent);
            return;
        }
        if (currentPath == null || currentPath.isEmpty() || !currentPath.contains("/")) {
            goHome();
            return;
        }
        int idx = currentPath.lastIndexOf('/');
        String parent = idx > 0 ? currentPath.substring(0, idx) : "";
        loadDir(parent);
    }

    private void playVideo(FileItem item) {
        try {
            String fileUrl;
            if (mode == 0) {
                fileUrl = smbClient.getFileUrl(item.path);
            } else if (mode == 1) {
                fileUrl = webdavClient.buildFileUrl(item.path);
            } else {
                fileUrl = LocalClient.fileUrl(item.path);
            }
            // 把「当前文件夹里的所有视频」做成播放列表带过去，播放器里可以上一集/下一集/自动连播
            ArrayList<String> urls = new ArrayList<>();
            ArrayList<String> names = new ArrayList<>();
            int index = -1;
            for (FileItem f : items) {
                if (f.isDirectory || !isVideo(f.name)) continue;
                try {
                    String u;
                    if (mode == 0) u = smbClient.getFileUrl(f.path);
                    else if (mode == 1) u = webdavClient.buildFileUrl(f.path);
                    else u = LocalClient.fileUrl(f.path);
                    if (f.path != null && f.path.equals(item.path)) index = urls.size();
                    urls.add(u);
                    names.add(f.name);
                } catch (Exception ignored) {
                }
            }
            Intent intent = new Intent(this, PlayerActivity.class);
            intent.putExtra("url", fileUrl);
            intent.putExtra("name", item.name);
            intent.putExtra("mode", mode);
            intent.putExtra("user", user);
            intent.putExtra("pass", pass);
            intent.putExtra("folder", folderOf(item));
            intent.putExtra("host", host);
            intent.putExtra("share", share);
            ArrayList<String> subNames = new ArrayList<>();
            for (FileItem f : items) {
                if (f.isDirectory || f.name == null) continue;
                String lower = f.name.toLowerCase(java.util.Locale.ROOT);
                if (lower.endsWith(".srt") || lower.endsWith(".ass")
                        || lower.endsWith(".ssa") || lower.endsWith(".vtt")) {
                    subNames.add(f.name);
                }
            }
            intent.putExtra("sublist", subNames.toArray(new String[0]));
            intent.putExtra("plist", urls.toArray(new String[0]));
            intent.putExtra("pnames", names.toArray(new String[0]));
            intent.putExtra("pindex", index);
            startActivity(intent);
        } catch (Exception e) {
            Toast.makeText(this, "无法播放：" + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    /** 字幕/片头片尾按文件所在文件夹算：搜索结果里用文件自己的父目录，不用当前路径 */
    private String folderOf(FileItem item) {
        if (!searching && searchSnapshot == null) {
            return currentPath == null ? "" : currentPath;
        }
        String p = item == null ? "" : (item.path == null ? "" : item.path);
        int idx = p.lastIndexOf('/');
        return idx > 0 ? p.substring(0, idx) : "";
    }

    private void viewImage(FileItem item) {
        Intent intent = new Intent(this, ImageActivity.class);
        intent.putExtra("mode", mode);
        intent.putExtra("host", host);
        intent.putExtra("share", share);
        intent.putExtra("user", user);
        intent.putExtra("pass", pass);
        intent.putExtra("path", item.path);
        intent.putExtra("name", item.name);
        // 同目录图片列表：电视上用左右键翻页
        ArrayList<String> paths = new ArrayList<>();
        ArrayList<String> names = new ArrayList<>();
        int index = -1;
        for (FileItem f : items) {
            if (f.isDirectory || !isImage(f.name)) continue;
            if (f.path != null && f.path.equals(item.path)) index = paths.size();
            paths.add(f.path);
            names.add(f.name);
        }
        intent.putExtra("ilist", paths.toArray(new String[0]));
        intent.putExtra("inames", names.toArray(new String[0]));
        intent.putExtra("iindex", index);
        startActivity(intent);
    }

    private static boolean isVideo(String name) {
        if (name == null) return false;
        String n = name.toLowerCase(java.util.Locale.ROOT);
        return n.endsWith(".mp4") || n.endsWith(".mkv") || n.endsWith(".avi")
                || n.endsWith(".mov") || n.endsWith(".flv") || n.endsWith(".ts")
                || n.endsWith(".m4v") || n.endsWith(".3gp") || n.endsWith(".wmv")
                || n.endsWith(".webm") || n.endsWith(".mpg") || n.endsWith(".mpeg")
                || n.endsWith(".rmvb") || n.endsWith(".rm");
    }

    private static boolean isImage(String name) {
        if (name == null) return false;
        String n = name.toLowerCase(java.util.Locale.ROOT);
        return n.endsWith(".jpg") || n.endsWith(".jpeg") || n.endsWith(".png")
                || n.endsWith(".gif") || n.endsWith(".bmp") || n.endsWith(".webp");
    }

    @Override
    public void onBackPressed() {
        if (searching) {
            searching = false;
            searchKeyword = "";
            searchSnapshot = null;
            searchChildPath = null;
            loadDir(searchSourcePath == null ? currentPath : searchSourcePath);
            return;
        }
        goParent();
    }

    // ---------- 列表适配器 ----------

    private class ItemAdapter extends BaseAdapter {
        @Override
        public int getCount() {
            return items.size();
        }

        @Override
        public Object getItem(int position) {
            return items.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            ViewHolder holder;
            if (convertView == null) {
                LinearLayout row = new LinearLayout(BrowseActivity.this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(android.view.Gravity.CENTER_VERTICAL);
                row.setPadding(dp(14), dp(12), dp(16), dp(12));
                row.setBackgroundResource(R.drawable.list_item_bg);
                // 不抢焦点，焦点交给 ListView 管理，保证 onItemClick 正常触发
                row.setFocusable(false);
                row.setClickable(false);

                TextView badge = new TextView(BrowseActivity.this);
                badge.setTextSize(11);
                badge.setTextColor(getResources().getColor(R.color.badge_text));
                badge.setGravity(android.view.Gravity.CENTER);
                badge.setSingleLine(true);
                badge.setFocusable(false);
                badge.setClickable(false);


                LinearLayout textCol = new LinearLayout(BrowseActivity.this);
                textCol.setOrientation(LinearLayout.VERTICAL);
                LinearLayout.LayoutParams colLp = new LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                colLp.leftMargin = dp(14);
                textCol.setFocusable(false);
                textCol.setClickable(false);

                TextView name = new TextView(BrowseActivity.this);
                name.setTextSize(17);
                name.setTextColor(getResources().getColor(R.color.text_primary));
                name.setSingleLine(true);
                name.setEllipsize(android.text.TextUtils.TruncateAt.END);
                name.setFocusable(false);
                name.setClickable(false);

                TextView meta = new TextView(BrowseActivity.this);
                meta.setTextSize(12);
                meta.setTextColor(getResources().getColor(R.color.text_muted));
                meta.setSingleLine(true);
                meta.setPadding(0, dp(3), 0, 0);
                meta.setFocusable(false);
                meta.setClickable(false);

                textCol.addView(name);
                textCol.addView(meta);

                TextView arrow = new TextView(BrowseActivity.this);
                arrow.setText("›");
                arrow.setTextSize(20);
                arrow.setTextColor(getResources().getColor(R.color.text_tertiary));
                arrow.setFocusable(false);
                arrow.setClickable(false);
                LinearLayout.LayoutParams arrowLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                arrowLp.leftMargin = dp(10);

                row.addView(badge, new LinearLayout.LayoutParams(dp(72), dp(40)));
                row.addView(textCol, colLp);
                row.addView(arrow, arrowLp);

                holder = new ViewHolder();
                holder.badge = badge;
                holder.name = name;
                holder.meta = meta;
                holder.arrow = arrow;
                convertView = row;
                convertView.setTag(holder);
            } else {
                holder = (ViewHolder) convertView.getTag();
            }

            FileItem item = items.get(position);
            if (item.isDirectory) {
                holder.badge.setText("目录");
                holder.badge.setBackgroundResource(R.drawable.badge_dir);
                holder.meta.setText("文件夹");
                holder.arrow.setVisibility(View.VISIBLE);
            } else if (isVideo(item.name)) {
                holder.badge.setText("视频");
                holder.badge.setBackgroundResource(R.drawable.badge_video);
                holder.meta.setText(formatSize(item.size) + timeSuffix(item.modified));
                holder.arrow.setVisibility(View.GONE);
            } else if (isImage(item.name)) {
                holder.badge.setText("图片");
                holder.badge.setBackgroundResource(R.drawable.badge_image);
                holder.meta.setText(formatSize(item.size) + timeSuffix(item.modified));
                holder.arrow.setVisibility(View.GONE);
            } else {
                holder.badge.setText("文件");
                holder.badge.setBackgroundResource(R.drawable.badge_file);
                holder.meta.setText(formatSize(item.size) + timeSuffix(item.modified));
                holder.arrow.setVisibility(View.GONE);
            }
            holder.name.setText(item.name);

            holder.badge.setVisibility(View.VISIBLE);
            return convertView;
        }

        private String timeSuffix(String modified) {
            return (modified != null && !modified.isEmpty()) ? "   " + modified : "";
        }

        private String formatSize(long size) {
            if (size < 1024) return size + " B";
            if (size < 1024 * 1024) return String.format("%.1f KB", size / 1024.0);
            if (size < 1024 * 1024 * 1024) return String.format("%.1f MB", size / 1024.0 / 1024.0);
            return String.format("%.2f GB", size / 1024.0 / 1024.0 / 1024.0);
        }
    }

    private static class ViewHolder {
        TextView badge;
        TextView name;
        TextView meta;
        TextView arrow;
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }
}
