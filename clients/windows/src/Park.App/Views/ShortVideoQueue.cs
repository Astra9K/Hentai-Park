using Park.App.Services;
using Park.Core.Models;
using Park.Library;

namespace Park.App.Views;

// Keep the source query and cursor independent of the directory's subsequent navigation.
internal sealed class ShortVideoQueue(
    IEnumerable<WorkItem> items, int page, string? cursor, bool hasMore,
    IEnumerable<string> previousCursors, Func<WorkItem, bool> visible,
    Func<int, string?, CancellationToken, Task<WorkPage>>? load, bool drama = false, bool mixed = false)
{
    private readonly HashSet<string> cursors = new(previousCursors, StringComparer.Ordinal);
    private readonly HashSet<string> seen = new(items.Select(item => item.Uid), StringComparer.Ordinal);
    internal List<WorkItem> Items { get; } = items.ToList();
    internal bool AutoPlay { get; set; }
    internal bool HasMore => hasMore;
    internal bool IsDrama => drama;
    /// <summary>Rows come from several sites. Ordinary sites need their detail to name the playable episode.</summary>
    internal bool IsMixed => mixed;
    internal bool GestureMode { get; set; }
    /// <summary>The last swipe, so a clip that cannot play is passed in the same direction.</summary>
    internal int Direction { get; set; } = 1;
    private readonly Dictionary<string, int> webOnly = new(StringComparer.Ordinal);

    /// <summary>The site's own web player takes every gesture, so it cannot be part of a swiped stream.</summary>
    internal void PassWebPlayer(string source) => webOnly[source] = webOnly.GetValueOrDefault(source) + 1;
    private readonly Dictionary<string, WorkDetail> details = new(StringComparer.Ordinal);

    internal static bool Visible(WorkItem item) =>
        item.MediaKind == "video" && !AppHost.Instance.CurrentBlockEngine.IsBlocked(item);

    internal static WorkDetail Detail(WorkItem item) =>
        new(item, "", "", [], null, item.RawJson["singleChapterId"]?.ToString() ?? "_", [], [], [], []);

    internal async Task<WorkDetail> ResolveAsync(WorkItem item, CancellationToken token)
    {
        if (!mixed || !string.IsNullOrEmpty(item.RawJson["singleChapterId"]?.ToString()) ||
            AppHost.Instance.Sources.GetSource(item.Source)?.Manifest.Category == "shortvideo") return Detail(item);
        if (details.TryGetValue(item.Uid, out var known)) return known;
        var detail = await AppHost.Instance.Sources.FetchDetailAsync(item.Source, item.Id, item, token);
        token.ThrowIfCancellationRequested();
        if (detail.Item.Uid != item.Uid || detail.EffectiveChapters.Count == 0) throw new InvalidDataException();
        return details[item.Uid] = detail;
    }

    internal static async Task<(ChapterInfo Chapter, double Position)> ResumeAsync(WorkDetail target, CancellationToken token)
    {
        var library = AppHost.Instance.Library;
        var progress = await library.GetChapterProgressAsync(target.Item.Source, target.Item.Id, token);
        var history = await library.GetWorkHistoryAsync(target.Item, token);
        var resume = PlaybackResolver.Resolve(target, history, progress);
        var chapter = target.EffectiveChapters.FirstOrDefault(row => row.Id == resume?.ChapterId) ?? target.EffectiveChapters[0];
        return (chapter, MediaPlayerView.ResumePosition(progress.GetValueOrDefault(chapter.Id)));
    }

    // Each translated search term has its own page counter and cursor namespace.
    // Rotate active terms so a long first result set cannot starve the others.
    internal static ShortVideoQueue FromSearch(IEnumerable<WorkItem> rows,
        IEnumerable<(string Word, WorkPage Page)> pages, bool drama,
        Func<string, int, string?, CancellationToken, Task<WorkPage>> search)
    {
        var pending = new Queue<(string Word, int Page, string? Cursor, HashSet<string> Seen)>();
        foreach (var (word, first) in pages)
        {
            if (!first.HasNext) continue;
            var visited = new HashSet<string>(StringComparer.Ordinal);
            if (!string.IsNullOrEmpty(first.Cursor)) visited.Add(first.Cursor);
            pending.Enqueue((word, 1, first.Cursor, visited));
        }
        async Task<WorkPage> Load(int number, string? cursor, CancellationToken ct)
        {
            var term = pending.Peek();
            var result = await search(term.Word, term.Page + 1, term.Cursor, ct);
            ct.ThrowIfCancellationRequested();
            pending.Dequeue();
            if (result.HasNext && (string.IsNullOrEmpty(result.Cursor) || term.Seen.Add(result.Cursor)))
                pending.Enqueue((term.Word, term.Page + 1, result.Cursor, term.Seen));
            return result with { Cursor = null, HasNext = pending.Count > 0 };
        }
        return new(rows.Where(Visible).ToArray(), 1, null, pending.Count > 0, [], Visible, Load, drama);
    }

    internal async Task<WorkDetail?> AtAsync(int index, CancellationToken token, int direction = 0)
    {
        if (Items.Count == 0) return null;
        // A direct list click targets exactly one row. Stepping may skip rows
        // hidden after opening the queue, including blocks only found in details.
        var lastPage = page + 4;
        var broken = 0;
        while (index >= 0)
        {
            token.ThrowIfCancellationRequested();
            if (index >= Items.Count) await ExtendAsync(index, lastPage, token);
            if (index >= Items.Count) return null;
            var item = Items[index];
            if (visible(item) && (direction == 0 || !AppHost.Instance.CurrentBlockEngine.IsBlocked(item) &&
                webOnly.GetValueOrDefault(item.Source) < 2))
            {
                if (!drama)
                {
                    if (!mixed || direction == 0) return await ResolveAsync(item, token);
                    // A site busy with verification must not hold the swipe for its full timeout.
                    using var limit = CancellationTokenSource.CreateLinkedTokenSource(token);
                    limit.CancelAfter(TimeSpan.FromSeconds(10));
                    try { return await ResolveAsync(item, limit.Token); }
                    catch (Exception error) when (!token.IsCancellationRequested && ++broken < 4)
                    {
                        // One dead video must not stop the stream.
                        Park.Core.Diagnostics.AppLog.Instance.Error(error, action: "detail");
                        index += Math.Sign(direction);
                        continue;
                    }
                }
                var detail = await AppHost.Instance.Sources.FetchDetailAsync(item.Source, item.Id, item, token);
                token.ThrowIfCancellationRequested();
                if (detail.Item.Uid == item.Uid && detail.EffectiveChapters.Count > 0 &&
                    visible(item) && !AppHost.Instance.CurrentBlockEngine.IsBlocked(detail)) return detail;
            }
            if (direction == 0) return null;
            index += Math.Sign(direction);
        }
        return null;
    }

    internal async Task PrefetchAsync(int index, CancellationToken token)
    {
        if (mixed && index >= Items.Count) await ExtendAsync(Items.Count, page + 4, token);
    }

    private Task? extending;

    private async Task ExtendAsync(int index, int lastPage, CancellationToken token)
    {
        if (!mixed)
        {
            await ReadMoreAsync(index, lastPage, token);
            return;
        }
        // Reading ahead and a swipe share one read. It outlives the page that started it,
        // because rows already taken from the stream cannot be requested again.
        if (extending is not { IsCompleted: false })
            extending = ReadMoreAsync(Items.Count, lastPage, CancellationToken.None);
        await extending.WaitAsync(token);
    }

    private async Task ReadMoreAsync(int index, int lastPage, CancellationToken token)
    {
        // Bound empty or entirely filtered pages per gesture. Manual retry can continue.
        while (index == Items.Count && hasMore && load != null && page < lastPage)
        {
            var result = await load(page + 1, cursor, token);
            token.ThrowIfCancellationRequested();
            page++;
            cursor = result.Cursor;
            hasMore = result.HasNext && (string.IsNullOrEmpty(cursor) || cursors.Add(cursor));
            foreach (var row in result.Sections.SelectMany(section => section.Items).Concat(result.Items))
                if ((mixed || row.Source == Items[0].Source) && row.MediaKind == "video" && seen.Add(row.Uid) && visible(row))
                    Items.Add(row);
        }
    }
}
