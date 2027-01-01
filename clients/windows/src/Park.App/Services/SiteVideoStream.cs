using Park.Core.Configuration;
using Park.Core.Models;
using Park.Engine.Sources;

namespace Park.App.Services;

/// <summary>
/// One endless list built from many sites. Every site keeps its own page, cursor and failure,
/// so a slow, broken or login-only site never holds back the others. UI thread only.
/// </summary>
internal sealed class SiteVideoStream
{
    private sealed class Lane(InstalledSourceRecord source)
    {
        internal InstalledSourceRecord Source { get; } = source;
        internal Queue<WorkItem> Buffer { get; } = new();
        internal HashSet<string> Cursors { get; } = new(StringComparer.Ordinal);
        internal int Page;
        internal int Empty;
        internal string? Cursor;
        internal bool More = true;
        internal Task? Pending;
    }

    // Leave plugin runtimes free for playback and detail reads.
    private const int Parallel = 4;
    private const int Batch = 8;
    private const int Ready = 24;
    private readonly List<Lane> lanes;

    internal Dictionary<string, string> Failures { get; } = new(StringComparer.Ordinal);

    internal SiteVideoStream(IEnumerable<InstalledSourceRecord> sources)
    {
        lanes = sources.Select(source => new Lane(source)).ToList();
        for (var i = lanes.Count - 1; i > 0; i--)
        {
            var other = Random.Shared.Next(i + 1);
            (lanes[i], lanes[other]) = (lanes[other], lanes[i]);
        }
    }

    // Live rooms have no end and no timeline, so they stay in their own player.
    internal static bool CanPlay(InstalledSourceRecord source) =>
        source.Enabled && source.Manifest is { Type: "video", Category: not "live", Feeds.Count: > 0 } manifest &&
        manifest.Capabilities is { Videos: true, MetadataOnly: false, RankingOnly: false };

    /// <summary>Matches the loader of a short video queue. Page and cursor live in each site instead.</summary>
    internal async Task<WorkPage> LoadAsync(int page, string? cursor, CancellationToken ct)
    {
        var rows = new List<WorkItem>();
        while (true)
        {
            ct.ThrowIfCancellationRequested();
            Drain(rows);
            StartMore();
            var running = lanes.Where(lane => lane.Pending != null).Select(lane => lane.Pending!).ToArray();
            if (rows.Count > 0 || running.Length == 0) break;
            await Task.WhenAny(running).WaitAsync(ct);
        }
        var more = lanes.Any(lane => lane.More || lane.Pending != null || lane.Buffer.Count > 0);
        return new WorkPage(rows, [], page, null, null, more, null);
    }

    // Take turns, and keep a fast site from filling the whole batch.
    private void Drain(List<WorkItem> rows)
    {
        for (var round = 0; round < 2; round++)
            foreach (var lane in lanes.ToArray())
            {
                if (rows.Count >= Batch) return;
                if (lane.Buffer.Count == 0) continue;
                rows.Add(lane.Buffer.Dequeue());
                lanes.Remove(lane);
                lanes.Add(lane);
            }
    }

    private void StartMore()
    {
        var running = lanes.Count(lane => lane.Pending != null);
        foreach (var lane in lanes)
        {
            if (running >= Parallel) return;
            if (lane.Pending != null || !lane.More || lane.Buffer.Count > 0) continue;
            running++;
            var reading = ReadAsync(lane);
            lane.Pending = reading.IsCompleted ? null : reading;
        }
    }

    private async Task ReadAsync(Lane lane)
    {
        // A read outlives the player page that asked for it, because every clip rebuilds that page.
        using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(50));
        try
        {
            await Task.Yield();
            var manifest = lane.Source.Manifest;
            var result = await AppHost.Instance.Sources.FetchFeedAsync(lane.Source.Key,
                manifest.OpeningFeed(AppSettings.Instance.HomePreferLatest), page: lane.Page + 1, cursor: lane.Cursor,
                ct: timeout.Token);
            lane.Page++;
            lane.Cursor = result.Cursor;
            lane.More = result.HasNext && (string.IsNullOrEmpty(result.Cursor) || lane.Cursors.Add(result.Cursor));
            var found = 0;
            foreach (var row in result.Sections.SelectMany(section => section.Items).Concat(result.Items))
            {
                if (row.MediaKind != "video") continue;
                lane.Buffer.Enqueue(row);
                found++;
            }
            lane.Empty = found == 0 ? lane.Empty + 1 : 0;
            if (lane.Empty >= 3) lane.More = false;
        }
        catch (Exception error)
        {
            lane.More = false;
            Failures[lane.Source.Key] = error is OperationCanceledException ? "请求超时" : "加载失败";
            Park.Core.Diagnostics.AppLog.Instance.Error(error, action: "feed");
        }
        finally
        {
            lane.Pending = null;
            // Keep clips ready before the viewer reaches the end of the list.
            if (lanes.Sum(row => row.Buffer.Count) < Ready) StartMore();
        }
    }
}
