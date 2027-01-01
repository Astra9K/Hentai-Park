using Park.App.Services;
using Park.Core.Configuration;
using Park.Core.Lifecycle;
using Park.Core.Models;
using Park.Native;
using Windows.Media.Core;

namespace Park.App.Views;

// A neighbouring episode can claim this route once. Unclaimed routes are revoked on unload.
internal sealed class ShortVideoPreview
{
    private VideoPlayback? playback;
    private MediaSource? media;
    private (string Source, string Work, string Chapter, string Script) identity;
    private long created;
    private AppSettings.PlaybackHistoryScope? scope;
    private bool mixed;

    // Site videos have their own preload count. Other queues keep the short video setting.
    private static bool Allowed(bool mixed) => (mixed ? AppSettings.Instance.SiteVideoAhead : AppSettings.Instance.ShortVideoAhead) > 0;

    internal async Task PrepareAsync(WorkItem item, string chapter, bool mixed, CancellationToken token)
    {
        var host = AppHost.Instance;
        var settings = AppSettings.Instance;
        this.mixed = mixed;
        if (scope != null || settings.Incognito || !Allowed(mixed) || host.CurrentBlockEngine.IsBlocked(item) ||
            host.Sources.GetSource(item.Source) is not { Enabled: true } source) return;
        scope = settings.BeginPlaybackHistory();
        identity = (item.Source, item.Id, chapter, source.ScriptSha256);
        try
        {
            var route = await host.Sources.OpenVideoAsync(item.Source, item.Id, chapter, token);
            created = Environment.TickCount64;
            playback = route;
            token.Register(Discard);
            if (mixed) await BufferAsync(route, token);
        }
        catch (Exception)
        {
            // A foreground open can offer retry or site verification.
        }
    }

    // Reads the container header and first samples, so the next clip starts without that round trip.
    private async Task BufferAsync(VideoPlayback route, CancellationToken token)
    {
        var source = MediaSource.CreateFromUri(route.Address);
        try { await source.OpenAsync().AsTask(token); }
        catch (Exception)
        {
            // The player opens the same route again and reports its own failure.
            source.Dispose();
            return;
        }
        if (playback != route || token.IsCancellationRequested) source.Dispose();
        else media = source;
    }

    /// <summary>The opened media for a claimed route. Null while it is still loading.</summary>
    internal MediaSource? TakeMedia() => Interlocked.Exchange(ref media, null);

    internal VideoPlayback? Take(WorkItem item, string chapter)
    {
        if (scope is { } history && AppSettings.Instance.MaySavePlayback(history) &&
            Allowed(mixed) && !AppHost.Instance.CurrentBlockEngine.IsBlocked(item) &&
            Environment.TickCount64 - created < 60_000 &&
            AppHost.Instance.Sources.GetSource(item.Source) is { Enabled: true } source &&
            identity == (item.Source, item.Id, chapter, source.ScriptSha256))
            return Interlocked.Exchange(ref playback, null);
        Discard();
        return null;
    }

    private void Discard()
    {
        TakeMedia()?.Dispose();
        if (Interlocked.Exchange(ref playback, null) is { } route)
            PendingDisposals.Instance.Add(Task.Run(route.Dispose));
    }
}
