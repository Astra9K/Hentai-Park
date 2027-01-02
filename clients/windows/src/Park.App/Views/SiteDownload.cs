using System.Text.Json.Nodes;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Park.App.Services;
using Park.App.Shell;
using Park.App.Theme;
using Park.Core.Configuration;
using Park.Core.Localization;
using Park.Core.Models;
using Park.Library;
using Store = Park.Native.Bindings.ProgressStore;

namespace Park.App.Views;

internal sealed class SiteDownload(SourceManifest site, CancellationToken token, Action<string> update)
{
    private static readonly HashSet<string> Running = new(StringComparer.Ordinal);
    private readonly HashSet<string> seen = new(StringComparer.Ordinal);
    private int pages, queued, skipped, errors;
    private string Report => $"{L.Tr("扫描页数")}  {pages}\n{L.Tr("入队作品")}  {queued}\n{L.Tr("跳过作品")}  {skipped}\n{L.Tr("扫描错误")}  {errors}";

    public static bool Supports(SourceManifest site) => site.Category != "live" && site.Feeds.Count > 0 &&
        site.Capabilities.Detail && (site.Type switch
        {
            "comic" => site.Capabilities.Chapter,
            "novel" => site.Capabilities.TextChapter,
            "video" => site.Capabilities.Videos,
            "article" or "voice" or "mixed" => true,
            _ => false
        });

    public static async Task ShowAsync(MainWindow window, FrameworkElement owner, SourceManifest site)
    {
        if (!Running.Add(site.Key)) return;
        using var cancel = new CancellationTokenSource();
        void Leave(object sender, RoutedEventArgs e) => cancel.Cancel();
        owner.Unloaded += Leave;
        try
        {
            var title = L.Tr("整站下载") + " · " + site.Name;
            var warning = new TextBlock { TextWrapping = TextWrapping.Wrap,
                Text = L.Tr("将逐页扫描全部栏目和分类，把可访问的作品加入队列。视频使用首选线路。可能消耗大量流量和存储空间，请保持页面打开。停止扫描不会取消已加入的任务。") };
            var confirm = ParkKit.CreateDialog(owner.XamlRoot, title, warning, primary: L.Tr("开始下载"), close: L.Tr("取消"));
            if (await window.ShowPromptAsync(confirm, () => owner.IsLoaded) != ContentDialogResult.Primary ||
                cancel.IsCancellationRequested || !owner.IsLoaded) return;
            var text = new TextBlock { TextWrapping = TextWrapping.Wrap };
            var bar = new ProgressBar { IsIndeterminate = true };
            var body = new StackPanel { Spacing = 12, Children = { bar, text } };
            var progress = ParkKit.CreateDialog(owner.XamlRoot, title, body, close: L.Tr("停止"));
            var scan = new SiteDownload(site, cancel.Token, value => text.Text = value);
            var done = false;
            progress.Closing += (_, args) =>
            {
                if (done) return;
                args.Cancel = owner.IsLoaded;
                cancel.Cancel();
            };
            var showing = progress.ShowAsync().AsTask();
            _ = showing.ContinueWith(_ => cancel.Cancel(), CancellationToken.None,
                TaskContinuationOptions.OnlyOnFaulted | TaskContinuationOptions.ExecuteSynchronously, TaskScheduler.Default);
            try
            {
                text.Text = scan.Report;
                await scan.RunAsync();
            }
            catch (OperationCanceledException) when (cancel.IsCancellationRequested) { }
            finally
            {
                done = true;
                bar.IsIndeterminate = false;
                bar.Visibility = Visibility.Collapsed;
                progress.CloseButtonText = L.Tr("关闭");
                text.Text = L.Tr(cancel.IsCancellationRequested ? "已取消" : "扫描结束") + "\n" + scan.Report;
                if (!owner.IsLoaded) progress.Hide();
            }
            await showing;
        }
        catch (Exception) { if (owner.IsLoaded) window.ShowToast(L.Tr("加载失败")); }
        finally { owner.Unloaded -= Leave; Running.Remove(site.Key); }
    }

    private async Task Attempt(Func<Task> action)
    {
        token.ThrowIfCancellationRequested();
        try { await action(); }
        catch (OperationCanceledException) when (token.IsCancellationRequested) { throw; }
        catch (Exception) { errors++; }
        update(Report);
    }

    private async Task RunAsync()
    {
        foreach (var feed in site.Feeds.DistinctBy(f => f.Key))
        {
            await Attempt(() => ScanPages(feed.Key, new()));
            var fields = SourceDirectoryView.Fields(feed);
            if (fields.Count > 0 && !fields.Any(f => f.Sensitive))
                await Attempt(() => Categories(feed.Key, fields, 0, new()));
        }
    }

    private async Task Categories(string feed, IReadOnlyList<FilterOptionDef> fields, int index, JsonObject values)
    {
        if (index == fields.Count) { await ScanPages(feed, values); return; }
        var field = fields[index];
        var choices = field.Values;
        if (field.Dynamic)
        {
            await Task.Delay(400, token);
            var parents = SourceDirectoryView.Parents(field, fields, values);
            if (parents == null) return;
            choices = await AppHost.Instance.Sources.FilterChoicesAsync(site.Key, new JsonObject
            {
                ["scope"] = "feed", ["feed"] = feed, ["filter"] = field.Key, ["values"] = parents
            }, token);
        }
        foreach (var choice in choices.DistinctBy(c => c.Value.ToJsonString()))
        {
            var next = (JsonObject)values.DeepClone();
            next[field.Key] = field.Type == "multi" ? new JsonArray(choice.Value.DeepClone()) : choice.Value.DeepClone();
            await Attempt(() => Categories(feed, fields, index + 1, next));
        }
    }

    private async Task ScanPages(string feed, JsonObject options)
    {
        var cursors = new HashSet<string>(StringComparer.Ordinal);
        var recent = new Queue<string>();
        var stale = 0;
        string? cursor = null;
        for (var number = 1; ; number++)
        {
            await Task.Delay(400, token);
            var page = await AppHost.Instance.Sources.FetchFeedAsync(site.Key, feed, number, cursor, options, token);
            pages++;
            update(Report);
            var rows = page.Items.Concat(page.Sections.SelectMany(s => s.Items)).ToArray();
            foreach (var row in rows)
            {
                token.ThrowIfCancellationRequested();
                if (string.IsNullOrWhiteSpace(row.Id) || row.RawJson["kind"]?.ToString() is { } kind && kind != "work" ||
                    !seen.Add(row.Id)) continue;
                await Attempt(async () => { if (await Enqueue(row)) queued++; else skipped++; });
            }
            if (!page.HasNext || page.TotalPages is > 0 && number >= page.TotalPages) break;
            cursor = page.Cursor;
            if (!string.IsNullOrWhiteSpace(cursor))
            {
                if (!cursors.Add(cursor)) throw new InvalidDataException();
            }
            // Some plugins return the same page with a fresh token forever.
            var ids = System.Text.Json.JsonSerializer.Serialize(rows.Select(r => r.Id).Order(StringComparer.Ordinal));
            stale = recent.Contains(ids) ? stale + 1 : 0;
            if (stale >= 3) throw new InvalidDataException();
            if (recent.Count == 8) recent.Dequeue();
            recent.Enqueue(ids);
        }
    }

    private static bool Excluded(WorkItem item) =>
        AppHost.Instance.CurrentBlockEngine.IsBlocked(item) || item.RawJson["previewOnly"]?.ToString() == "true" ||
        item.RawJson["media"] is JsonArray { Count: > 0 } media && media.All(m => m?["previewOnly"]?.ToString() == "true");

    private async Task<bool> Enqueue(WorkItem row)
    {
        if (Excluded(row)) return false;
        var app = AppHost.Instance;
        await Task.Delay(400, token);
        var detail = await app.Sources.FetchDetailAsync(site.Key, row.Id, row, token);
        token.ThrowIfCancellationRequested();
        var work = detail.Item;
        if (work.Source != site.Key || work.Id != row.Id || Excluded(work)) return false;
        if (work.MediaKind == "comic")
        {
            var seenChapters = new HashSet<string>(StringComparer.Ordinal);
            var added = false;
            foreach (var ch in detail.EffectiveChapters)
            {
                token.ThrowIfCancellationRequested();
                if (!seenChapters.Add(ch.Id) || app.Downloads.HasComicChapter(work, ch.Id)) continue;
                await app.Downloads.EnqueueAsync(work, ch.Id, ch.Title, token);
                added = true;
            }
            return added;
        }
        var bundle = DownloadCoordinator.IsAttachmentBundle(work);
        var existing = await Task.Run(() =>
        {
            using var store = Store.OpenWindowsDatabase(AppPaths.DatabaseFile);
            var task = store.DetailDownloadTask(site.Key, row.Id);
            if (task == null) return new HashSet<string>();
            if (!task.Completed || bundle) return null;
            return store.DownloadChapters(site.Key, row.Id).Select(c => c.Id).ToHashSet();
        }, token);
        token.ThrowIfCancellationRequested();
        if (existing == null) return false;
        if (bundle) { await app.Downloads.EnqueueNativeAsync(work, []); return true; }
        var chapters = detail.EffectiveChapters.Where(c => existing.Add(c.Id)).ToArray();
        if (chapters.Length == 0) return false;
        if (work.MediaKind == "video")
        {
            await Task.Delay(400, token);
            using var grant = await app.Sources.DownloadLinesAsync(work, chapters[0], token);
            var lines = grant.HostOptions();
            if (lines.Length == 0) throw new InvalidDataException();
            var line = lines[Math.Max(0, Array.FindIndex(lines, l => l.Preferred))];
            token.ThrowIfCancellationRequested();
            await app.Downloads.EnqueueNativeAsync(work, chapters, grant, line.Indices[0]);
        }
        else if (work.MediaKind == "novel") await app.Downloads.EnqueueNativeAsync(work, chapters);
        else return false;
        return true;
    }
}
