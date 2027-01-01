using System.Diagnostics;
using System.Numerics;
using Microsoft.Graphics.Canvas;
using Microsoft.Graphics.Canvas.Effects;
using Microsoft.Graphics.Canvas.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;
using Windows.Media.Playback;
using Park.Core.Configuration;

namespace Park.App.Services;

// Frame callbacks arrive on a media thread. Allow only one outstanding UI draw,
// and keep all Direct2D allocations, resizing and disposal on the UI thread.
internal sealed class VideoUpscale : IDisposable
{
    private readonly MediaPlayer player;
    private readonly Image image = new() { Stretch = Stretch.Uniform, IsHitTestVisible = false };
    private readonly Microsoft.UI.Dispatching.DispatcherQueue queue;
    private readonly Action<int> reduced;
    private CanvasRenderTarget? input;
    private CanvasImageSource? output;
    private ScaleEffect? scale;
    private SharpenEffect? sharp;
    private int level, queued, skipped, frames;
    private long started, lastFrame;
    private bool disposed;
    private (int width, int height, int mode) format;

    public VideoUpscale(MediaPlayer player, Grid surface, Action<int> reduced)
    {
        this.player = player;
        this.reduced = reduced;
        queue = surface.DispatcherQueue;
        surface.Children.Add(image);
        player.VideoFrameAvailable += Frame;
        SetLevel(AppSettings.Instance.VideoUpscale);
    }

    public void SetLevel(int value)
    {
        if (disposed || level == value) return;
        level = value;
        started = Stopwatch.GetTimestamp();
        lastFrame = 0;
        frames = 0;
        Interlocked.Exchange(ref skipped, 0);
        try
        {
            player.IsVideoFrameServerEnabled = value != 0;
            if (value == 0) Reset();
            else if (player.PlaybackSession.PlaybackState == MediaPlaybackState.Paused) Frame(player, null!);
        }
        catch { Disable(); }
    }

    // A decoder can accept frame-server mode without ever producing a frame.
    // Count only uninterrupted playback, never buffering or a user pause.
    public void CheckFrames(bool playing)
    {
        if (disposed || level == 0) return;
        if (!playing) { lastFrame = 0; return; }
        if (lastFrame == 0) lastFrame = Stopwatch.GetTimestamp();
        else if (Stopwatch.GetElapsedTime(lastFrame).TotalSeconds > 3) Disable();
    }

    private void Frame(MediaPlayer sender, object args)
    {
        if (Interlocked.Exchange(ref queued, 1) != 0)
        {
            Interlocked.Increment(ref skipped);
            return;
        }
        if (!queue.TryEnqueue(() =>
        {
            try
            {
                if (disposed || level == 0) return;
                Draw();
                if (++frames >= 60 && Stopwatch.GetElapsedTime(started).TotalSeconds >= 4)
                {
                    var lost = Interlocked.Exchange(ref skipped, 0);
                    var overloaded = lost > frames / 5;
                    frames = 0;
                    started = Stopwatch.GetTimestamp();
                    if (overloaded)
                    {
                        SetLevel(level - 1);
                        reduced(level);
                    }
                }
            }
            catch { Disable(); }
            finally { Interlocked.Exchange(ref queued, 0); }
        })) Interlocked.Exchange(ref queued, 0);
    }

    private void Draw()
    {
        var session = player.PlaybackSession;
        var width = (int)session.NaturalVideoWidth;
        var height = (int)session.NaturalVideoHeight;
        if (width <= 0 || height <= 0) return;
        if (format != (width, height, level))
        {
            Reset();
            var device = CanvasDevice.GetSharedDevice();
            var limit = level switch { 1 => 1280, 2 => 1920, _ => 2560 };
            var factor = Math.Clamp((float)limit / Math.Max(width, height), 1f, level == 1 ? 1.5f : 2f);
            // The original renderer is cheaper when no enlargement is needed.
            if (factor <= 1) { SetLevel(0); return; }
            input = new CanvasRenderTarget(device, width, height, 96);
            output = new CanvasImageSource(device, (int)(width * factor), (int)(height * factor), 96);
            scale = new ScaleEffect
            {
                Source = input, Scale = new Vector2(factor), BorderMode = EffectBorderMode.Hard,
                InterpolationMode = level switch
                {
                    1 => CanvasImageInterpolation.Linear,
                    2 => CanvasImageInterpolation.Cubic,
                    _ => CanvasImageInterpolation.HighQualityCubic
                }
            };
            sharp = new SharpenEffect
            {
                Source = scale, Amount = level switch { 1 => .24f, 2 => .45f, _ => .65f },
                Threshold = .035f
            };
            format = (width, height, level);
        }
        player.CopyFrameToVideoSurface(input!);
        using (var draw = output!.CreateDrawingSession(Microsoft.UI.Colors.Black))
            draw.DrawImage(sharp!);
        if (image.Source != output) image.Source = output;
        lastFrame = Stopwatch.GetTimestamp();
    }

    private void Reset()
    {
        image.Source = null;
        output = null;
        sharp?.Dispose(); sharp = null;
        scale?.Dispose(); scale = null;
        input?.Dispose(); input = null;
        format = default;
    }

    private void Disable()
    {
        level = 0;
        try { player.IsVideoFrameServerEnabled = false; } catch { }
        Reset();
        reduced(0);
    }

    public void Dispose()
    {
        if (disposed) return;
        disposed = true;
        player.VideoFrameAvailable -= Frame;
        Reset();
    }
}
