using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Park.App.Controls;
using Park.App.Services;
using Park.App.Shell;
using Park.App.Theme;
using Park.Core.Configuration;
using Park.Core.Localization;
using Park.Core.Models;
using Park.Engine.Sources;
using Park.Library;

namespace Park.App.Views;

/// <summary>Pick any video sites and watch them as one stream, with its favorites and history alongside.</summary>
internal static class SiteVideosView
{
    private const int PageSize = 60;
    /// <summary>Set by the player menu so returning lands on favorites or history.</summary>
    internal static int PendingTab = -1;

    internal static FrameworkElement Create(MainWindow window, WorkNavigationCallbacks navigation, bool play)
    {
        var colors = ParkTheme.Current;
        var page = new WorkspacePage();
        var layout = new StackPanel { Spacing = 14, Padding = new Thickness(0, 0, 0, 36) };
        var scroll = new ScrollViewer { Content = layout, VerticalScrollBarVisibility = ScrollBarVisibility.Auto };
        var tabs = new FlowWrapPanel { HorizontalSpacing = 8, VerticalSpacing = 8 };
        var body = new StackPanel { Spacing = 12 };
        layout.Children.Add(tabs);
        layout.Children.Add(body);
        page.SetScrollingBody(ParkKit.SerifHeader(L.Tr("站点视频")), null, scroll);

        var tab = 0;
        string? folder = null;
        var failures = new Dictionary<string, string>(StringComparer.Ordinal);
        CancellationTokenSource? pending = null;
        // Ticks stay local until confirmed. Saved sites that are missing now keep their place.
        var chosen = AppSettings.Instance.SiteVideoSites.ToHashSet(StringComparer.Ordinal);

        CancellationToken Restart()
        {
            pending?.Cancel();
            pending = new CancellationTokenSource();
            return pending.Token;
        }

        void Show()
        {
            if (PendingTab >= 0) { tab = PendingTab; PendingTab = -1; }
            tabs.Children.Clear();
            var labels = new[] { ("视频", "\uE714"), ("收藏", "\uE8F1"), ("历史", "\uE81C") };
            for (var i = 0; i < labels.Length; i++)
            {
                var index = i;
                tabs.Children.Add(ParkKit.TonalButton(L.Tr(labels[i].Item1), labels[i].Item2, selected: tab == i, onClick: () =>
                {
                    tab = index;
                    Show();
                }));
            }
            var token = Restart();
            body.Children.Clear();
            if (tab == 0) ShowSites();
            else _ = ShowSavedAsync(tab == 2, token);
        }

        InstalledSourceRecord[] Sites() => AppHost.Instance.Sources.AllSources.Where(SiteVideoStream.CanPlay).ToArray();

        async Task StartAsync(InstalledSourceRecord[] sites)
        {
            var token = Restart();
            body.Children.Clear();
            body.Children.Add(ParkKit.PageLoading());
            var stream = new SiteVideoStream(sites);
            try
            {
                var first = await stream.LoadAsync(1, null, token);
                var queue = new ShortVideoQueue(first.Items.Where(ShortVideoQueue.Visible).ToArray(), 1, null,
                    first.HasNext, [], ShortVideoQueue.Visible, stream.LoadAsync, mixed: true);
                if (!await PlayAsync(queue, 0, 1, token)) window.ShowToast(L.Tr("加载失败"), severity: InfoBarSeverity.Error);
            }
            catch (OperationCanceledException) { }
            catch (Exception error) { Report(error); }
            finally
            {
                failures = stream.Failures;
                if (tab == 0 && !token.IsCancellationRequested) ShowSites();
            }
        }

        FrameworkElement Options()
        {
            var settings = AppSettings.Instance;
            var muted = new ToggleSwitch { IsOn = settings.SiteVideoMuted, OnContent = string.Empty, OffContent = string.Empty };
            muted.Toggled += (_, _) => settings.SiteVideoMuted = muted.IsOn;
            var preload = new ComboBox { MinWidth = 96, ItemsSource = new[] { 0, 1, 2, 3, 4, 5 }, SelectedIndex = settings.SiteVideoPreload,
                IsEnabled = !settings.DataSavingMode };
            preload.SelectionChanged += (_, _) => { if (preload.SelectedIndex >= 0) settings.SiteVideoPreload = preload.SelectedIndex; };
            var rows = new StackPanel { Spacing = 4, MaxWidth = 520, HorizontalAlignment = HorizontalAlignment.Left };
            rows.Children.Add(LibraryAndSettingsViews.MakeSettingRow(L.Tr("进入视频页默认静音"), muted));
            rows.Children.Add(LibraryAndSettingsViews.MakeSettingRow(L.Tr("预加载视频数"), preload));
            return rows;
        }

        void ShowSites()
        {
            body.Children.Clear();
            var sites = Sites();
            if (sites.Length == 0)
            {
                body.Children.Add(ParkKit.EmptyState("\uE714", L.Tr("没有可用的视频站点")));
                return;
            }
            var checks = new List<CheckBox>();
            var start = ParkKit.PrimaryButton(L.Tr("确认并播放"), "\uE768");
            var all = ParkKit.TonalButton(L.Tr("全选"));
            var syncing = false;
            void Sync()
            {
                if (syncing) return;
                start.IsEnabled = checks.Any(check => check.IsChecked == true);
                ParkKit.SetTonalButtonLabel(all, L.Tr(checks.All(check => check.IsChecked == true) ? "取消全选" : "全选"));
            }
            body.Children.Add(new TextBlock
            {
                Text = L.Tr("勾选的站点会混在一起播放，上下滑动切换视频。"), TextWrapping = TextWrapping.Wrap,
                Foreground = colors.OnSurfaceVariant,
            });
            var actions = new FlowWrapPanel { HorizontalSpacing = 8, VerticalSpacing = 8 };
            actions.Children.Add(start);
            actions.Children.Add(all);
            body.Children.Add(actions);
            body.Children.Add(Options());
            foreach (var group in sites.GroupBy(site => site.Manifest.Category))
            {
                body.Children.Add(WorkDetailSection.Heading(L.DomainDisplayName(group.Key)));
                var row = new FlowWrapPanel { HorizontalSpacing = 20, VerticalSpacing = 6 };
                foreach (var site in group)
                {
                    var key = site.Key;
                    var label = failures.TryGetValue(key, out var problem)
                        ? $"{site.Manifest.Name} · {L.Tr(problem)}" : site.Manifest.Name;
                    var check = new CheckBox { Content = label, IsChecked = chosen.Contains(key), MinWidth = 0 };
                    check.Checked += (_, _) => { chosen.Add(key); Sync(); };
                    check.Unchecked += (_, _) => { chosen.Remove(key); Sync(); };
                    checks.Add(check);
                    row.Children.Add(check);
                }
                body.Children.Add(row);
            }
            all.Click += (_, _) =>
            {
                var select = checks.Any(check => check.IsChecked != true);
                syncing = true;
                foreach (var check in checks) check.IsChecked = select;
                syncing = false;
                Sync();
            };
            start.Click += (_, _) =>
            {
                AppSettings.Instance.SiteVideoSites = chosen.ToArray();
                _ = StartAsync(sites.Where(site => chosen.Contains(site.Key)).ToArray());
            };
            Sync();
        }

        async Task<bool> PlayAsync(ShortVideoQueue queue, int index, int direction, CancellationToken token)
        {
            var target = await queue.AtAsync(index, token, direction);
            token.ThrowIfCancellationRequested();
            if (target == null || !window.OwnsActivePage(page)) return target != null;
            var (chapter, position) = await ShortVideoQueue.ResumeAsync(target, token);
            token.ThrowIfCancellationRequested();
            if (window.OwnsActivePage(page)) MediaPlayerView.Open(window, target, chapter, position, workQueue: queue,
                preferences: AppSettings.Instance.SiteVideoMuted ? (1, true, 1) : null);
            return true;
        }

        void Report(Exception error)
        {
            Park.Core.Diagnostics.AppLog.Instance.Error(error, action: "videos");
            if (window.OwnsActivePage(page)) window.ShowToast(L.Tr("加载失败"), severity: InfoBarSeverity.Error);
        }

        // Favorites and history open the same player and can be swiped through in the order shown.
        async Task ShowSavedAsync(bool history, CancellationToken token)
        {
            body.Children.Add(ParkKit.PageLoading());
            try
            {
                var library = AppHost.Instance.Library;
                var entries = history ? await library.GetHistoryAsync(500, token) : [];
                var favorites = history ? [] : await library.GetFavoritesAsync(ct: token);
                token.ThrowIfCancellationRequested();
                bool Playable(WorkItem item) => item.MediaKind == "video" &&
                    AppHost.Instance.Sources.GetSource(item.Source) is { Enabled: true } source && source.Manifest.Category != "live";
                var videos = favorites.Where(entry => Playable(entry.Item)).ToArray();
                var folders = videos.SelectMany(entry => entry.Categories).Distinct(StringComparer.Ordinal).Order(StringComparer.Ordinal).ToArray();
                if (folder is { Length: > 0 } && !folders.Contains(folder)) folder = null;
                var items = (history
                    ? entries.Select(entry => entry.Item).Where(Playable)
                    : videos.Where(entry => folder == null || (folder.Length == 0 ? entry.Categories.Count == 0 : entry.Categories.Contains(folder)))
                        .Select(entry => entry.Item)).DistinctBy(item => item.Uid).ToArray();
                body.Children.Clear();
                if (!history)
                {
                    var bar = new FlowWrapPanel { HorizontalSpacing = 8, VerticalSpacing = 8 };
                    void Folder(string label, string? value) => bar.Children.Add(ParkKit.TonalButton(label, selected: folder == value,
                        onClick: () => { folder = value; Show(); }));
                    Folder(L.Tr("全部"), null);
                    if (folders.Length > 0) Folder(L.Tr("未分类"), "");
                    foreach (var name in folders) Folder(name, name);
                    bar.Children.Add(ParkKit.TonalButton(L.Tr("管理收藏夹"), "\uE8B7", onClick: async () =>
                    {
                        await CategoryManagerDialog.ShowAsync(page.XamlRoot, library);
                        if (tab == 1) Show();
                    }));
                    body.Children.Add(bar);
                }
                if (items.Length == 0)
                {
                    body.Children.Add(ParkKit.EmptyState(history ? "\uE81C" : "\uE8F1", L.Tr(history ? "暂无内容" : "还没有收藏的视频")));
                    return;
                }
                async void Play(WorkItem item)
                {
                    try
                    {
                        var queue = new ShortVideoQueue(items, 1, null, false, [], ShortVideoQueue.Visible, null, mixed: true);
                        await PlayAsync(queue, queue.Items.FindIndex(row => row.Uid == item.Uid), 0, token);
                    }
                    catch (OperationCanceledException) { }
                    catch (Exception error) { Report(error); }
                }
                var actions = navigation with
                {
                    OpenWork = (item, background) => { if (background) navigation.OpenWork(item, true); else Play(item); },
                };
                var grid = new FluidCardGridPanel { Aspect = 4d / 3, HorizontalSpacing = 10, VerticalSpacing = 14 };
                var more = ParkKit.TonalButton(L.Tr("加载更多"));
                more.HorizontalAlignment = HorizontalAlignment.Center;
                var shown = 0;
                void Append()
                {
                    foreach (var item in items.Skip(shown).Take(PageSize))
                        grid.Children.Add(WorkCardBuilder.CreateCard(item, actions, width: double.NaN, aspectRatio: grid.Aspect,
                            customizeMenu: menu =>
                            {
                                var details = new MenuFlyoutItem { Text = L.Tr("作品详情") };
                                details.Click += (_, _) => window.OpenWork(item);
                                menu.Items.Add(details);
                                if (!history) return;
                                var remove = new MenuFlyoutItem { Text = L.Tr("移除记录") };
                                remove.Click += async (_, _) =>
                                {
                                    try
                                    {
                                        await library.RemoveHistoryAsync(entries.Where(entry => entry.Item.Uid == item.Uid).ToArray());
                                        if (tab == 2) Show();
                                    }
                                    catch (Exception error) { Report(error); }
                                };
                                menu.Items.Add(remove);
                            }));
                    shown = Math.Min(items.Length, shown + PageSize);
                    more.Visibility = shown < items.Length ? Visibility.Visible : Visibility.Collapsed;
                }
                more.Click += (_, _) => Append();
                Append();
                body.Children.Add(grid);
                body.Children.Add(more);
            }
            catch (OperationCanceledException) { }
            catch (Exception error)
            {
                body.Children.Clear();
                body.Children.Add(ParkKit.EmptyState("\uE783", L.Tr("加载失败"), action: ParkKit.TonalButton(L.Tr("重试"), onClick: Show)));
                Report(error);
            }
        }

        // Returning from the player shows new favorites, history and site failures.
        // The page stays mounted under the player, so Loaded alone misses that return.
        var active = false;
        void Enter()
        {
            if (active || !page.IsLoaded) return;
            active = true;
            Show();
            if (!play) return;
            play = false;
            var sites = Sites().Where(site => chosen.Contains(site.Key)).ToArray();
            if (sites.Length > 0) _ = StartAsync(sites);
        }
        void Leave()
        {
            if (!active) return;
            active = false;
            pending?.Cancel();
        }
        page.Loaded += (_, _) => { if (SectionLifecycle.IsActive(page)) Enter(); };
        page.Unloaded += (_, _) => Leave();
        SectionLifecycle.OnActivated(page, Enter);
        SectionLifecycle.OnDeactivated(page, Leave);
        return page;
    }
}
