using Microsoft.UI.Dispatching;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Park.App.Views;
using Park.Core.Localization;

namespace Park.App.Services;

// 换集会重建播放器，音声还可能转入迷你播放条，因此定时状态由应用持有，只保留到本次退出。
// 所有窗口共用界面线程，只在该线程读写。
internal static class SleepTimer
{
    private static readonly int[] Choices = [10, 15, 30, 45, 60, 90];
    private static DispatcherQueueTimer? _timer;
    private static long _deadline;
    private static int _minutes;

    internal static bool AfterCurrent { get; private set; }
    internal static bool Active => AfterCurrent || _deadline != 0;
    internal static event Action? Changed;
    internal static event Action? Expired;

    private static void Start(int minutes)
    {
        AfterCurrent = false;
        _minutes = minutes;
        _deadline = Environment.TickCount64 + minutes * 60_000L;
        if (_timer == null)
        {
            _timer = DispatcherQueue.GetForCurrentThread().CreateTimer();
            _timer.Interval = TimeSpan.FromSeconds(1);
            _timer.Tick += (_, _) => Tick();
        }
        _timer.Start();
        Changed?.Invoke();
    }

    private static void StopAfterCurrent()
    {
        Clear();
        AfterCurrent = true;
        Changed?.Invoke();
    }

    private static void Cancel()
    {
        Clear();
        Changed?.Invoke();
    }

    private static void Clear()
    {
        _timer?.Stop();
        _deadline = 0;
        _minutes = 0;
        AfterCurrent = false;
    }

    private static void Tick()
    {
        if (_deadline == 0 || Environment.TickCount64 < _deadline) return;
        // 先清除定时，之后手动播放不会被再次打断。
        Clear();
        DesktopAudio.Pause();
        Changed?.Invoke();
        Expired?.Invoke();
    }

    // 当前内容自然结束时调用。返回 true 表示应停在这里，不再连播。
    internal static bool FinishCurrent()
    {
        if (!AfterCurrent) return false;
        Cancel();
        return true;
    }

    internal static string? Status()
    {
        if (AfterCurrent) return L.Tr("播完当前内容后停止");
        if (_deadline == 0) return null;
        var left = Math.Max(0, _deadline - Environment.TickCount64) / 1000d;
        return L.Tr("剩余 {time}", new Dictionary<string, object?> { ["time"] = PlaybackClock.FormatTime(left) });
    }

    internal static MenuFlyout CreateMenu(bool allowAfterCurrent)
    {
        var menu = new MenuFlyout();
        var status = new MenuFlyoutItem { IsEnabled = false };
        var divider = new MenuFlyoutSeparator();
        menu.Items.Add(status);
        menu.Items.Add(divider);
        void Add(Func<string> label, Func<bool> selected, Action choose)
        {
            var option = new RadioMenuFlyoutItem { Text = label(), GroupName = "SleepTimer" };
            option.Click += (_, _) => choose();
            menu.Opening += (_, _) =>
            {
                option.Text = label();
                option.IsChecked = selected();
            };
            menu.Items.Add(option);
        }
        Add(() => L.Tr("关闭"), () => !Active, Cancel);
        if (allowAfterCurrent) Add(() => L.Tr("播完当前内容后停止"), () => AfterCurrent, StopAfterCurrent);
        foreach (var minutes in Choices)
            Add(() => L.Tr("{count} 分钟", new Dictionary<string, object?> { ["count"] = minutes }),
                () => _deadline != 0 && _minutes == minutes, () => Start(minutes));
        menu.Opening += (_, _) =>
        {
            var text = _deadline == 0 ? null : Status();
            status.Text = text ?? "";
            status.Visibility = divider.Visibility = text == null ? Visibility.Collapsed : Visibility.Visible;
        };
        return menu;
    }
}
