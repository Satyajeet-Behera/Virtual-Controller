namespace BondPad.VirtualGamepad;

/// <summary>
/// Windows-side bounded hybrid real-time input buffer used by VirtualControllerEngine.
///
/// Guarantees:
/// - Quick button press/release transitions (change in Buttons or GuideRequested) are queued
///   in a bounded 16-slot FIFO ring buffer so rapid taps arriving within a single submission
///   interval are NEVER overwritten before reaching the virtual Xbox backend.
/// - Pure analog stick / trigger changes coalesce into a single latest-analog slot so stale
///   analog movement never builds up lag.
/// - Failsafe neutral resets atomically purge all queued transitions and prioritize Neutral.
/// </summary>
public sealed class RealTimeInputBuffer
{
    private readonly object _lock = new();
    private readonly MappedControllerState[] _transitions;
    private int _head;
    private int _tail;
    private int _count;

    private XInputButtons _lastButtons = XInputButtons.None;
    private bool _lastGuide;
    private MappedControllerState _latestAnalog = MappedControllerState.Neutral;
    private bool _hasPendingAnalog;
    private bool _hasPendingNeutralReset;

    public long PreservedTransitions { get; private set; }
    public long CoalescedAnalogStates { get; private set; }
    public long DroppedOverflowTransitions { get; private set; }

    public RealTimeInputBuffer(int transitionCapacity = 16)
    {
        if (transitionCapacity < 4) transitionCapacity = 4;
        _transitions = new MappedControllerState[transitionCapacity];
    }

    public void Enqueue(MappedControllerState state)
    {
        lock (_lock)
        {
            bool digitalChanged = (state.Buttons != _lastButtons) || (state.GuideRequested != _lastGuide);
            _lastButtons = state.Buttons;
            _lastGuide = state.GuideRequested;
            _latestAnalog = state;

            if (digitalChanged)
            {
                if (_count == _transitions.Length)
                {
                    _head = (_head + 1) % _transitions.Length;
                    _count--;
                    DroppedOverflowTransitions++;
                }
                _transitions[_tail] = state;
                _tail = (_tail + 1) % _transitions.Length;
                _count++;
                PreservedTransitions++;
                _hasPendingAnalog = false;
            }
            else
            {
                if (_hasPendingAnalog)
                {
                    CoalescedAnalogStates++;
                }
                _hasPendingAnalog = true;
            }
        }
    }

    public void EnqueueNeutralFailsafe()
    {
        lock (_lock)
        {
            _head = 0;
            _tail = 0;
            _count = 0;
            _lastButtons = XInputButtons.None;
            _lastGuide = false;
            _latestAnalog = MappedControllerState.Neutral;
            _hasPendingAnalog = false;
            _hasPendingNeutralReset = true;
        }
    }

    public void Clear()
    {
        lock (_lock)
        {
            _head = 0;
            _tail = 0;
            _count = 0;
            _hasPendingAnalog = false;
            _hasPendingNeutralReset = false;
        }
    }

    public bool TryDequeue(out MappedControllerState state, out bool isFailsafeReset)
    {
        lock (_lock)
        {
            if (_hasPendingNeutralReset)
            {
                _hasPendingNeutralReset = false;
                state = MappedControllerState.Neutral;
                isFailsafeReset = true;
                return true;
            }

            if (_count > 0)
            {
                state = _transitions[_head];
                _head = (_head + 1) % _transitions.Length;
                _count--;
                isFailsafeReset = false;
                return true;
            }

            if (_hasPendingAnalog)
            {
                _hasPendingAnalog = false;
                state = _latestAnalog;
                isFailsafeReset = false;
                return true;
            }

            state = MappedControllerState.Neutral;
            isFailsafeReset = false;
            return false;
        }
    }

    public bool HasPending
    {
        get
        {
            lock (_lock)
            {
                return _hasPendingNeutralReset || _count > 0 || _hasPendingAnalog;
            }
        }
    }
}
