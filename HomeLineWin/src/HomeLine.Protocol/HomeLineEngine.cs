using Microsoft.Extensions.Logging;

namespace HomeLine.Protocol;

public enum CallUiStage
{
    Idle,
    Outgoing,
    Incoming,
    Connected,
    Ended
}

public sealed record CallLegSummary(
    string CallId,
    string PeerUuid,
    string PeerName,
    string PeerIp,
    ushort RemoteAudioPort,
    ushort LocalAudioPort,
    string CodecName,
    bool IsV2,
    bool IsRelayed,
    string? BridgeName);

public sealed record CallStateSnapshot(
    CallUiStage Stage,
    CallLegSummary? ActiveLeg,
    CallLegSummary? HeldLeg,
    CallLegSummary? WaitingLeg,
    CallLegSummary? PendingLeg,
    bool IsConferenceHost,
    string? ActiveConfId,
    IReadOnlyList<ConfMember> ConferenceMembers,
    bool IsMuted,
    bool IsLocalHold,
    bool IsRemoteHold,
    bool IsLocalRecording,
    bool IsRemoteRecording,
    bool RemoteIsOnOtherCall,
    bool FirewallBlockedHint,
    CallEndReason? EndReason,
    string? EndedPeerName,
    VoiceRuntimeStats AudioStats,
    long ConnectedSinceMs);

public sealed record CallHistoryRecord(
    string Id,
    string PeerUuid,
    string PeerName,
    string PeerIp,
    ushort PeerPort,
    CallDirection Direction,
    long TimestampMs,
    int DurationSeconds,
    bool WasConference = false);

public sealed class HomeLineEngine : IDisposable
{
    private sealed class CallLeg
    {
        public required string CallId { get; init; }
        public required string PeerUuid { get; init; }
        public required string PeerName { get; set; }
        public required string PeerIp { get; set; }
        public ushort RemoteAudioPort { get; set; }
        public ushort LocalAudioPort { get; set; }
        public string CodecName { get; set; } = "opus";
        public bool IsV2 { get; set; } = true;
        public bool IsRelayed { get; set; }
        public string? BridgeName { get; set; }
        public SignalingSession? Session { get; set; }
        public long ConnectedAtMs { get; set; }
        public long LastMessageAtMs { get; set; } = Environment.TickCount64;
        public bool IsIncoming { get; init; }
        public string? ConfId { get; set; }
        public string? HostUuid { get; set; }

        public CallLegSummary ToSummary() => new(
            CallId,
            PeerUuid,
            PeerName,
            PeerIp,
            RemoteAudioPort,
            LocalAudioPort,
            CodecName,
            IsV2,
            IsRelayed,
            BridgeName);
    }

    private readonly ILogger? _logger;
    private readonly Lock _sync = new();
    private readonly CancellationTokenSource _rootCts = new();
    private readonly List<CallLeg> _confHostLegs = [];
    private readonly List<CallLeg> _pendingConfDialLegs = [];

    private Func<string, bool>? _isPeerBlocked;
    private Func<bool>? _isDndEnabled;
    private IPcmAudioBridge? _audioBridge;
    private bool _bindLoopbackOnly;
    private bool _firewallRelayAttempted;

    private string _localUuid = string.Empty;
    private string _localName = ProtocolConstants.AppName;
    private ushort _signalingPort = ProtocolConstants.TcpSignalingPort;

    private CallLeg? _activeLeg;
    private CallLeg? _heldLeg;
    private CallLeg? _waitingLeg;
    private CallLeg? _outgoingLeg;
    private CallLeg? _incomingLeg;
    private CancellationTokenSource? _outgoingTimeoutCts;
    private CancellationTokenSource? _endedResetCts;

    private bool _isConferenceHost;
    private string? _activeConfId;
    private IReadOnlyList<ConfMember> _remoteConfMembers = [];
    private bool _isMuted;
    private bool _isLocalHold;
    private bool _isRemoteHold;
    private bool _isLocalRecording;
    private bool _isRemoteRecording;
    private bool _remoteIsOnOtherCall;
    private bool _firewallBlockedHint;
    private CallEndReason? _endReason;
    private string? _endedPeerName;

    public SignalingServer SignalingServer { get; }
    public LinkQualityTracker LinkQualityTracker { get; }
    public DiscoveryManager Discovery { get; }
    public UdpVoiceEngine VoiceEngine { get; }

    public event Action<CallStateSnapshot>? CallStateChanged;
    public event Action<CallHistoryRecord>? CallLogged;
    public event Action<bool>? RecordingRequestedByUserOrEngine;
    public event Action? FirewallBlockedDetected;

    public HomeLineEngine(ILogger? logger = null)
    {
        _logger = logger;
        SignalingServer = new SignalingServer(logger);
        LinkQualityTracker = new LinkQualityTracker();
        Discovery = new DiscoveryManager(LinkQualityTracker, logger);
        VoiceEngine = new UdpVoiceEngine(logger);

        SignalingServer.IncomingSessionAccepted += HandleIncomingTcpSession;
    }

    public async Task<bool> StartAsync(
        string localUuid,
        string localName,
        string? localColor,
        IPcmAudioBridge audioBridge,
        ushort signalingPort = ProtocolConstants.TcpSignalingPort,
        bool enableDiscovery = true,
        bool bindLoopbackOnly = false,
        Func<string, bool>? isPeerBlocked = null,
        Func<bool>? isDndEnabled = null,
        CancellationToken ct = default)
    {
        _localUuid = localUuid;
        _localName = localName;
        _signalingPort = signalingPort;
        _audioBridge = audioBridge;
        _bindLoopbackOnly = bindLoopbackOnly;
        _isPeerBlocked = isPeerBlocked;
        _isDndEnabled = isDndEnabled;

        var bound = await SignalingServer.StartAsync(signalingPort, ct).ConfigureAwait(false);
        Discovery.UpdateIdentity(localUuid, localName, localColor, SignalingServer.ListenPort);
        Discovery.Start(enableDiscovery);

        _ = Task.Run(() => KeepaliveAndWatchdogLoopAsync(_rootCts.Token));
        PublishState();
        return bound;
    }

    public void UpdateIdentity(string name, string? color)
    {
        _localName = name;
        Discovery.UpdateIdentity(_localUuid, name, color, SignalingServer.ListenPort > 0 ? SignalingServer.ListenPort : _signalingPort);
    }

    public async Task<bool> StartCallAsync(
        string peerUuid,
        string peerName,
        string peerIp,
        ushort peerSignalingPort = ProtocolConstants.TcpSignalingPort,
        bool peerSupportsV2 = true,
        CancellationToken ct = default)
    {
        lock (_sync)
        {
            if (_outgoingLeg is not null || _incomingLeg is not null || _activeLeg is not null)
            {
                return false;
            }
        }

        var localAudioPort = VoiceEngine.PrepareUdpPort(loopbackOnly: _bindLoopbackOnly);
        var callId = Guid.NewGuid().ToString("D");

        var session = await SignalingClient.ConnectAsync(peerIp, peerSignalingPort, ProtocolConstants.DirectConnectTimeoutMs, _logger, ct)
            .ConfigureAwait(false);
        string? bridgeName = null;
        var relayed = false;
        string? viaUuid = null;
        string? toUuid = null;

        if (session is null)
        {
            var relay = Discovery.FindRelayCandidate(peerUuid);
            if (relay is not null)
            {
                session = await SignalingClient.ConnectAsync(relay.Ip, relay.Port, ProtocolConstants.DirectConnectTimeoutMs, _logger, ct)
                    .ConfigureAwait(false);
                if (session is not null)
                {
                    relayed = true;
                    bridgeName = relay.Name;
                    viaUuid = relay.Uuid;
                    toUuid = peerUuid;
                }
            }
        }

        if (session is null)
        {
            ShowEndedState(peerName, CallEndReason.Failed);
            return false;
        }

        var leg = new CallLeg
        {
            CallId = callId,
            PeerUuid = peerUuid,
            PeerName = peerName,
            PeerIp = peerIp,
            LocalAudioPort = localAudioPort,
            IsV2 = peerSupportsV2,
            IsRelayed = relayed,
            BridgeName = bridgeName,
            Session = session,
            IsIncoming = false
        };

        lock (_sync)
        {
            _outgoingLeg = leg;
            _remoteIsOnOtherCall = false;
            _endReason = null;
            _endedPeerName = null;
            _firewallBlockedHint = false;
            _firewallRelayAttempted = false;
        }

        AttachLegCallbacks(leg);

        var version = peerSupportsV2 ? ProtocolConstants.ProtocolVersion : ProtocolConstants.ProtocolVersionV1;
        var caps = peerSupportsV2 ? CallCapabilities.DefaultV2 : null;
        var invite = new InviteMessage(
            _localUuid,
            _localName,
            localAudioPort,
            callId,
            caps,
            Via: viaUuid,
            TargetUuid: toUuid,
            Version: version);

        await session.SendAsync(invite, ct).ConfigureAwait(false);
        ArmOutgoingTimeout(callId);
        PublishState();
        return true;
    }

    public async Task AcceptIncomingAsync()
    {
        CallLeg? leg;
        lock (_sync)
        {
            leg = _incomingLeg;
            if (leg is null) return;
            _incomingLeg = null;
            _activeLeg = leg;
            _isLocalHold = false;
            _isRemoteHold = false;
            _isMuted = false;
            _isConferenceHost = false;
            _activeConfId = leg.ConfId;
            _remoteConfMembers = [];
        }

        await AcceptAndStartLegAudioAsync(leg).ConfigureAwait(false);
    }

    public void DeclineIncoming()
    {
        CallLeg? leg;
        lock (_sync)
        {
            leg = _incomingLeg;
            _incomingLeg = null;
        }

        if (leg is null) return;
        leg.Session?.SendAndForget(new RejectMessage(leg.CallId, ProtocolConstants.ProtocolVersion));
        leg.Session?.CloseAfterDelay();
        LogHistory(leg, CallDirection.Missed, 0);
        ShowEndedState(leg.PeerName, CallEndReason.Declined);
    }

    public async Task AcceptWaitingHoldCurrentAsync()
    {
        CallLeg? waitLeg;
        CallLeg? prevActive;
        lock (_sync)
        {
            waitLeg = _waitingLeg;
            prevActive = _activeLeg;
            if (waitLeg is null || prevActive is null) return;

            _waitingLeg = null;
            _heldLeg = prevActive;
            _activeLeg = waitLeg;
            _isLocalHold = false;
            _isRemoteHold = false;
        }

        prevActive.Session?.SendAndForget(new HoldMessage(prevActive.CallId, ProtocolConstants.ProtocolVersion));
        await AcceptAndStartLegAudioAsync(waitLeg).ConfigureAwait(false);
    }

    public async Task AcceptWaitingEndCurrentAsync()
    {
        CallLeg? waitLeg;
        CallLeg? prevActive;
        lock (_sync)
        {
            waitLeg = _waitingLeg;
            prevActive = _activeLeg;
            if (waitLeg is null) return;

            _waitingLeg = null;
            _activeLeg = waitLeg;
            _isLocalHold = false;
            _isRemoteHold = false;
        }

        if (prevActive is not null)
        {
            TerminateLegWithEnd(prevActive, CallEndReason.Normal, logHistory: true);
        }
        await AcceptAndStartLegAudioAsync(waitLeg).ConfigureAwait(false);
    }

    public void DeclineWaiting()
    {
        CallLeg? waitLeg;
        lock (_sync)
        {
            waitLeg = _waitingLeg;
            _waitingLeg = null;
        }

        if (waitLeg is null) return;
        waitLeg.Session?.SendAndForget(new RejectMessage(waitLeg.CallId, ProtocolConstants.ProtocolVersion));
        waitLeg.Session?.CloseAfterDelay();
        LogHistory(waitLeg, CallDirection.Missed, 0);
        PublishState();
    }

    public void SwapHeldAndActive()
    {
        CallLeg? toActive;
        CallLeg? toHold;
        lock (_sync)
        {
            if (_heldLeg is null || _activeLeg is null) return;
            toHold = _activeLeg;
            toActive = _heldLeg;
            _activeLeg = toActive;
            _heldLeg = toHold;
            _isLocalHold = false;
            _isRemoteHold = false;
        }

        toHold.Session?.SendAndForget(new HoldMessage(toHold.CallId, ProtocolConstants.ProtocolVersion));
        toActive.Session?.SendAndForget(new ResumeMessage(toActive.CallId, ProtocolConstants.ProtocolVersion));
        StartAudioForSingleLeg(toActive);
        PublishState();
    }

    public void ToggleMute()
    {
        lock (_sync)
        {
            _isMuted = !_isMuted;
            VoiceEngine.SetMuted(_isMuted);
        }
        PublishState();
    }

    public void SetMuted(bool muted)
    {
        lock (_sync)
        {
            _isMuted = muted;
            VoiceEngine.SetMuted(muted);
        }
        PublishState();
    }

    public void ToggleHold()
    {
        bool nextHold;
        List<CallLeg> targets;
        lock (_sync)
        {
            if (_activeLeg is null && _confHostLegs.Count == 0) return;
            _isLocalHold = !_isLocalHold;
            nextHold = _isLocalHold;
            VoiceEngine.SetOnHold(_isLocalHold || _isRemoteHold);
            targets = CollectActiveLegsLocked();
        }

        foreach (var leg in targets)
        {
            leg.Session?.SendAndForget(nextHold
                ? new HoldMessage(leg.CallId, ProtocolConstants.ProtocolVersion)
                : new ResumeMessage(leg.CallId, ProtocolConstants.ProtocolVersion));
        }

        PublishState();
    }

    public void SetLocalRecording(bool on)
    {
        List<CallLeg> targets;
        lock (_sync)
        {
            if (_isLocalRecording == on) return;
            _isLocalRecording = on;
            targets = CollectActiveLegsLocked();
        }

        foreach (var leg in targets.Where(static l => l.IsV2))
        {
            leg.Session?.SendAndForget(new RecMessage(leg.CallId, on, ProtocolConstants.ProtocolVersion));
        }

        RecordingRequestedByUserOrEngine?.Invoke(on);
        PublishState();
    }

    public async Task<bool> AddConferenceParticipantAsync(
        string peerUuid,
        string peerName,
        string peerIp,
        ushort peerPort = ProtocolConstants.TcpSignalingPort,
        CancellationToken ct = default)
    {
        string confId;
        List<CallLeg> existingLegs;
        ushort hostAudioPort;

        lock (_sync)
        {
            if (_activeLeg is null && !_isConferenceHost)
            {
                return false;
            }

            if (_confHostLegs.Count + _pendingConfDialLegs.Count >= ProtocolConstants.MaxConferenceParticipants - 1)
            {
                return false;
            }

            if (!_isConferenceHost && _activeLeg is not null)
            {
                _isConferenceHost = true;
                _activeConfId = Guid.NewGuid().ToString("D");
                _confHostLegs.Add(_activeLeg);
            }

            confId = _activeConfId!;
            existingLegs = _confHostLegs.ToList();
            hostAudioPort = VoiceEngine.PrepareUdpPort(_activeLeg?.LocalAudioPort ?? 0, _bindLoopbackOnly);
        }

        foreach (var leg in existingLegs.Where(static l => l.IsV2))
        {
            leg.Session?.SendAndForget(new AddMessage(leg.CallId, peerUuid, peerName, ProtocolConstants.ProtocolVersion));
        }
        BroadcastConferenceMembers();

        var dialSession = await SignalingClient.ConnectAsync(peerIp, peerPort, ProtocolConstants.DirectConnectTimeoutMs, _logger, ct)
            .ConfigureAwait(false);
        if (dialSession is null)
        {
            return false;
        }

        var dialCallId = Guid.NewGuid().ToString("D");
        var dialLeg = new CallLeg
        {
            CallId = dialCallId,
            PeerUuid = peerUuid,
            PeerName = peerName,
            PeerIp = peerIp,
            LocalAudioPort = hostAudioPort,
            Session = dialSession,
            ConfId = confId,
            HostUuid = _localUuid,
            IsIncoming = false
        };

        lock (_sync)
        {
            _pendingConfDialLegs.Add(dialLeg);
        }
        AttachLegCallbacks(dialLeg);

        var invite = new InviteMessage(
            _localUuid,
            _localName,
            hostAudioPort,
            dialCallId,
            CallCapabilities.DefaultV2,
            ConfId: confId,
            HostUuid: _localUuid,
            Version: ProtocolConstants.ProtocolVersion);

        await dialSession.SendAsync(invite, ct).ConfigureAwait(false);
        PublishState();
        return true;
    }

    public void MergeHeldIntoConference()
    {
        lock (_sync)
        {
            if (_activeLeg is null || _heldLeg is null) return;
            _isConferenceHost = true;
            _activeConfId ??= Guid.NewGuid().ToString("D");
            if (!_confHostLegs.Contains(_activeLeg)) _confHostLegs.Add(_activeLeg);
            if (!_confHostLegs.Contains(_heldLeg)) _confHostLegs.Add(_heldLeg);
            _heldLeg.Session?.SendAndForget(new ResumeMessage(_heldLeg.CallId, ProtocolConstants.ProtocolVersion));
            _heldLeg = null;
            _isLocalHold = false;
            _isRemoteHold = false;
        }

        SyncConferenceAudioMixer();
        BroadcastConferenceMembers();
        PublishState();
    }

    public void RemoveConferenceParticipant(string peerUuid)
    {
        CallLeg? target;
        List<CallLeg> remaining;
        bool tearDownAll;

        lock (_sync)
        {
            if (!_isConferenceHost) return;
            target = _confHostLegs.FirstOrDefault(l => string.Equals(l.PeerUuid, peerUuid, StringComparison.Ordinal));
            if (target is null) return;

            _confHostLegs.Remove(target);
            tearDownAll = _confHostLegs.Count == 0 && _pendingConfDialLegs.Count == 0;
            remaining = _confHostLegs.ToList();
            _activeLeg = remaining.FirstOrDefault();
            if (tearDownAll)
            {
                _isConferenceHost = false;
                _activeConfId = null;
            }
        }

        TerminateLegWithEnd(target, CallEndReason.Normal, logHistory: true, wasConf: true);
        if (tearDownAll)
        {
            VoiceEngine.Stop();
            ShowEndedState("Group Call", CallEndReason.Normal);
        }
        else
        {
            SyncConferenceAudioMixer();
            BroadcastConferenceMembers();
            PublishState();
        }
    }

    public void EndCurrentCall()
    {
        CallLeg? outgoing;
        CallLeg? active;
        CallLeg? waiting;
        CallLeg? held;
        List<CallLeg> confLegs;
        List<CallLeg> pendingConf;
        bool isConfHost;
        string? activeConfId;

        lock (_sync)
        {
            outgoing = _outgoingLeg;
            active = _activeLeg;
            waiting = _waitingLeg;
            held = _heldLeg;
            isConfHost = _isConferenceHost;
            activeConfId = _activeConfId;
            confLegs = _confHostLegs.ToList();
            pendingConf = _pendingConfDialLegs.ToList();

            if (outgoing is not null)
            {
                _outgoingLeg = null;
                _outgoingTimeoutCts?.Cancel();
            }
            else if (isConfHost)
            {
                _confHostLegs.Clear();
                _pendingConfDialLegs.Clear();
                _activeLeg = null;
                _heldLeg = null;
                _waitingLeg = null;
                _isConferenceHost = false;
                _activeConfId = null;
            }
            else if (active is not null)
            {
                _activeLeg = null;
                if (waiting is not null)
                {
                    _waitingLeg = null;
                }
            }
        }

        if (outgoing is not null)
        {
            outgoing.Session?.SendAndForget(new EndMessage(outgoing.CallId, ProtocolConstants.ProtocolVersion));
            outgoing.Session?.CloseAfterDelay();
            LogHistory(outgoing, CallDirection.Outgoing, 0);
            ShowEndedState(outgoing.PeerName, CallEndReason.Normal);
            return;
        }

        if (isConfHost)
        {
            VoiceEngine.Stop();
            foreach (var leg in confLegs.Concat(pendingConf))
            {
                TerminateLegWithEnd(leg, CallEndReason.Normal, logHistory: true, wasConf: true);
            }
            if (waiting is not null)
            {
                waiting.Session?.SendAndForget(new BusyMessage(waiting.CallId, ProtocolConstants.ProtocolVersion));
                waiting.Session?.CloseAfterDelay();
            }
            if (held is not null)
            {
                TerminateLegWithEnd(held, CallEndReason.Normal, logHistory: true);
            }
            ShowEndedState("Group Call", CallEndReason.Normal);
            return;
        }

        if (active is not null)
        {
            var isConfGuest = activeConfId is not null && active.IsV2;
            if (isConfGuest)
            {
                active.Session?.SendAndForget(new LeaveMessage(active.CallId, ProtocolConstants.ProtocolVersion));
                active.Session?.CloseAfterDelay();
                LogHistory(active, active.IsIncoming ? CallDirection.Incoming : CallDirection.Outgoing, CalcDurationSeconds(active), wasConf: true);
            }
            else
            {
                TerminateLegWithEnd(active, CallEndReason.Normal, logHistory: true);
            }

            if (waiting is not null)
            {
                waiting.Session?.SendAndForget(new BusyMessage(waiting.CallId, ProtocolConstants.ProtocolVersion));
                waiting.Session?.CloseAfterDelay();
                LogHistory(waiting, CallDirection.Missed, 0);
            }

            lock (_sync)
            {
                _activeConfId = null;
                _remoteConfMembers = [];
                if (_heldLeg is not null)
                {
                    _activeLeg = _heldLeg;
                    _heldLeg = null;
                    _isLocalHold = false;
                    _isRemoteHold = false;
                }
                else
                {
                    VoiceEngine.Stop();
                }
            }

            if (_activeLeg is not null)
            {
                _activeLeg.Session?.SendAndForget(new ResumeMessage(_activeLeg.CallId, ProtocolConstants.ProtocolVersion));
                StartAudioForSingleLeg(_activeLeg);
                PublishState();
            }
            else
            {
                ShowEndedState(active.PeerName, CallEndReason.Normal);
            }
        }
    }

    public CallStateSnapshot SnapshotState()
    {
        lock (_sync)
        {
            var stage = _incomingLeg is not null ? CallUiStage.Incoming
                : _outgoingLeg is not null ? CallUiStage.Outgoing
                : (_activeLeg is not null || (_isConferenceHost && _confHostLegs.Count > 0)) ? CallUiStage.Connected
                : _endReason.HasValue ? CallUiStage.Ended
                : CallUiStage.Idle;

            return new CallStateSnapshot(
                stage,
                _activeLeg?.ToSummary(),
                _heldLeg?.ToSummary(),
                _waitingLeg?.ToSummary(),
                (_incomingLeg ?? _outgoingLeg)?.ToSummary(),
                _isConferenceHost,
                _activeConfId,
                _remoteConfMembers,
                _isMuted,
                _isLocalHold,
                _isRemoteHold,
                _isLocalRecording,
                _isRemoteRecording,
                _remoteIsOnOtherCall,
                _firewallBlockedHint,
                _endReason,
                _endedPeerName,
                VoiceEngine.GetStatsSnapshot(),
                _activeLeg?.ConnectedAtMs ?? 0);
        }
    }

    private void HandleIncomingTcpSession(SignalingSession session)
    {
        var handledFirst = false;

        session.MessageReceived += msg =>
        {
            if (handledFirst)
            {
                return;
            }

            switch (msg)
            {
                case WhoAmIMessage w:
                    handledFirst = true;
                    session.SendAndForget(new IAmMessage(_localUuid, _localName,
                        SignalingServer.ListenPort > 0 ? SignalingServer.ListenPort : _signalingPort,
                        ProtocolConstants.ProtocolVersion));
                    session.CloseAfterDelay();
                    break;

                case PingMessage ping:
                    handledFirst = true;
                    session.SendAndForget(new PongMessage(ping.CallId, ping.Ts, ProtocolConstants.ProtocolVersion));
                    session.CloseAfterDelay();
                    break;

                case HelloMessage hello:
                    handledFirst = true;
                    Discovery.HandleIncomingHello(hello, session.RemoteIp, session);
                    break;

                case PeersMessage peers:
                    handledFirst = true;
                    Discovery.HandleIncomingPeersMessage(peers, session.RemoteIp);
                    session.CloseAfterDelay();
                    break;

                case InviteMessage invite:
                    handledFirst = true;
                    HandleIncomingInvite(invite, session);
                    break;

                default:
                    handledFirst = true;
                    session.Close();
                    break;
            }
        };
    }

    private void HandleIncomingInvite(InviteMessage invite, SignalingSession session)
    {
        if (string.Equals(invite.Uuid, _localUuid, StringComparison.Ordinal))
        {
            session.Close();
            return;
        }

        // Relay forwarding request ("via" == localUuid && "to" != null)
        if (string.Equals(invite.Via, _localUuid, StringComparison.Ordinal) &&
            !string.IsNullOrEmpty(invite.TargetUuid) &&
            !string.Equals(invite.TargetUuid, _localUuid, StringComparison.Ordinal))
        {
            var target = Discovery.GetPeer(invite.TargetUuid);
            if (target is null)
            {
                session.SendAndForget(new RejectMessage(invite.CallId, invite.Version));
                session.CloseAfterDelay();
                return;
            }

            RelayBridge.StartBridge(invite.CallId, session, session.RemoteIp, invite, target.Ip, target.Port, _logger);
            return;
        }

        var dnd = _isDndEnabled?.Invoke() == true;
        var blocked = _isPeerBlocked?.Invoke(invite.Uuid) == true;
        if (dnd || blocked)
        {
            session.SendAndForget(new RejectMessage(invite.CallId, ProtocolConstants.ProtocolVersion));
            session.CloseAfterDelay();
            CallLogged?.Invoke(new CallHistoryRecord(
                Guid.NewGuid().ToString("D"),
                invite.Uuid,
                invite.Name,
                session.RemoteIp,
                ProtocolConstants.TcpSignalingPort,
                CallDirection.Missed,
                DateTimeOffset.UtcNow.ToUnixTimeMilliseconds(),
                0));
            return;
        }

        bool isCallWaiting;
        lock (_sync)
        {
            var hasBusySlot = _heldLeg is not null ||
                              _waitingLeg is not null ||
                              _incomingLeg is not null ||
                              _outgoingLeg is not null ||
                              _isConferenceHost ||
                              _activeConfId is not null;

            if (hasBusySlot)
            {
                session.SendAndForget(new BusyMessage(invite.CallId, ProtocolConstants.ProtocolVersion));
                session.CloseAfterDelay();
                CallLogged?.Invoke(new CallHistoryRecord(
                    Guid.NewGuid().ToString("D"),
                    invite.Uuid,
                    invite.Name,
                    session.RemoteIp,
                    ProtocolConstants.TcpSignalingPort,
                    CallDirection.Missed,
                    DateTimeOffset.UtcNow.ToUnixTimeMilliseconds(),
                    0));
                return;
            }

            isCallWaiting = _activeLeg is not null;
        }

        var localAudioPort = VoiceEngine.PrepareUdpPort(loopbackOnly: _bindLoopbackOnly);
        var negotiatedCodec = invite.Version >= ProtocolConstants.ProtocolVersion
            ? SignalingCodec.ChooseCodec(invite.Caps?.Codecs ?? ["pcm16"], OpusCapability.LocalSupportedCodecs)
            : "pcm16";

        var leg = new CallLeg
        {
            CallId = invite.CallId,
            PeerUuid = invite.Uuid,
            PeerName = invite.Name,
            PeerIp = session.RemoteIp,
            RemoteAudioPort = invite.AudioPort,
            LocalAudioPort = localAudioPort,
            CodecName = negotiatedCodec,
            IsV2 = invite.Version >= ProtocolConstants.ProtocolVersion,
            Session = session,
            IsIncoming = true,
            ConfId = invite.ConfId,
            HostUuid = invite.HostUuid
        };

        AttachLegCallbacks(leg);

        lock (_sync)
        {
            if (isCallWaiting)
            {
                _waitingLeg = leg;
            }
            else
            {
                _incomingLeg = leg;
            }
        }

        session.SendAndForget(isCallWaiting && invite.Version >= ProtocolConstants.ProtocolVersion
            ? new WaitingMessage(invite.CallId, ProtocolConstants.ProtocolVersion)
            : new RingingMessage(invite.CallId, ProtocolConstants.ProtocolVersion));

        PublishState();
    }

    private void AttachLegCallbacks(CallLeg leg)
    {
        if (leg.Session is null) return;

        leg.Session.MessageReceived += msg => HandleSessionMessage(leg, msg);
        leg.Session.Disconnected += () => HandleSessionDisconnected(leg);
    }

    private void HandleSessionMessage(CallLeg leg, SignalingMessage msg)
    {
        leg.LastMessageAtMs = Environment.TickCount64;

        switch (msg)
        {
            case RingingMessage:
                lock (_sync)
                {
                    if (_outgoingLeg?.CallId == leg.CallId) _remoteIsOnOtherCall = false;
                }
                PublishState();
                break;

            case WaitingMessage:
                lock (_sync)
                {
                    if (_outgoingLeg?.CallId == leg.CallId) _remoteIsOnOtherCall = true;
                }
                PublishState();
                break;

            case AcceptMessage accept:
                HandleAcceptMessage(leg, accept);
                break;

            case RejectMessage:
                HandleRemoteRejectOrBusy(leg, CallEndReason.Declined);
                break;

            case BusyMessage:
                HandleRemoteRejectOrBusy(leg, CallEndReason.Busy);
                break;

            case HoldMessage:
                lock (_sync)
                {
                    if (_activeLeg?.CallId == leg.CallId)
                    {
                        _isRemoteHold = true;
                        VoiceEngine.SetOnHold(true);
                    }
                }
                PublishState();
                break;

            case ResumeMessage:
                lock (_sync)
                {
                    if (_activeLeg?.CallId == leg.CallId)
                    {
                        _isRemoteHold = false;
                        VoiceEngine.SetOnHold(_isLocalHold);
                    }
                }
                PublishState();
                break;

            case RecMessage rec:
                var forwardToConf = false;
                List<CallLeg> others = [];
                lock (_sync)
                {
                    _isRemoteRecording = rec.On;
                    if (_isConferenceHost)
                    {
                        forwardToConf = true;
                        others = _confHostLegs.Where(l => l.CallId != leg.CallId && l.IsV2).ToList();
                    }
                }
                if (forwardToConf)
                {
                    foreach (var other in others)
                    {
                        other.Session?.SendAndForget(new RecMessage(other.CallId, rec.On, ProtocolConstants.ProtocolVersion));
                    }
                }
                PublishState();
                break;

            case ConfMessage conf:
                lock (_sync)
                {
                    if (!_isConferenceHost && _activeLeg?.CallId == leg.CallId)
                    {
                        _activeConfId = conf.ConfId;
                        _remoteConfMembers = conf.Members;
                    }
                }
                PublishState();
                break;

            case PingMessage ping:
                leg.Session?.SendAndForget(new PongMessage(ping.CallId, ping.Ts, ProtocolConstants.ProtocolVersion));
                break;

            case PongMessage:
                break;

            case LeaveMessage:
            case EndMessage:
                HandleRemoteEndOrLeave(leg);
                break;
        }
    }

    private void HandleAcceptMessage(CallLeg leg, AcceptMessage accept)
    {
        var negotiated = accept.Version >= ProtocolConstants.ProtocolVersion && leg.IsV2
            ? SignalingCodec.ChooseCodec(["opus", "pcm16"], accept.Caps?.Codecs ?? ["pcm16"])
            : "pcm16";

        var isPendingConfDial = false;
        lock (_sync)
        {
            if (_outgoingLeg?.CallId == leg.CallId)
            {
                _outgoingTimeoutCts?.Cancel();
                _outgoingLeg = null;
                leg.RemoteAudioPort = accept.AudioPort;
                leg.CodecName = negotiated;
                leg.IsV2 = accept.Version >= ProtocolConstants.ProtocolVersion && leg.IsV2;
                leg.ConnectedAtMs = Environment.TickCount64;
                _activeLeg = leg;
                _remoteIsOnOtherCall = false;
                _isLocalHold = false;
                _isRemoteHold = false;
            }
            else if (_pendingConfDialLegs.Remove(leg))
            {
                isPendingConfDial = true;
                leg.RemoteAudioPort = accept.AudioPort;
                leg.CodecName = negotiated;
                leg.IsV2 = accept.Version >= ProtocolConstants.ProtocolVersion;
                leg.ConnectedAtMs = Environment.TickCount64;
                _confHostLegs.Add(leg);
            }
            else
            {
                return;
            }
        }

        if (isPendingConfDial)
        {
            SyncConferenceAudioMixer();
            BroadcastConferenceMembers();
            if (_isLocalRecording && leg.IsV2)
            {
                leg.Session?.SendAndForget(new RecMessage(leg.CallId, true, ProtocolConstants.ProtocolVersion));
            }
        }
        else
        {
            StartAudioForSingleLeg(leg);
        }

        PublishState();
    }

    private async Task AcceptAndStartLegAudioAsync(CallLeg leg)
    {
        if (leg.Session is null) return;

        var caps = leg.IsV2 ? CallCapabilities.DefaultV2 : null;
        var version = leg.IsV2 ? ProtocolConstants.ProtocolVersion : ProtocolConstants.ProtocolVersionV1;
        await leg.Session.SendAsync(new AcceptMessage(leg.CallId, leg.LocalAudioPort, caps, version)).ConfigureAwait(false);

        lock (_sync)
        {
            leg.ConnectedAtMs = Environment.TickCount64;
            _firewallBlockedHint = false;
            _firewallRelayAttempted = false;
        }

        StartAudioForSingleLeg(leg);
        PublishState();
    }

    private void StartAudioForSingleLeg(CallLeg leg)
    {
        if (_audioBridge is null) return;
        var knownIps = Discovery.GetPeer(leg.PeerUuid)?.AllIps ?? [leg.PeerIp];
        var ep = new ConferenceEndpoint(
            leg.PeerUuid,
            leg.PeerIp,
            leg.RemoteAudioPort,
            knownIps,
            leg.IsV2,
            leg.CodecName);

        VoiceEngine.StartOneToOne(ep, _audioBridge, _bindLoopbackOnly);
    }

    private void SyncConferenceAudioMixer()
    {
        if (_audioBridge is null) return;
        List<ConferenceEndpoint> endpoints;
        lock (_sync)
        {
            endpoints = _confHostLegs.Select(l => new ConferenceEndpoint(
                l.PeerUuid,
                l.PeerIp,
                l.RemoteAudioPort,
                Discovery.GetPeer(l.PeerUuid)?.AllIps ?? [l.PeerIp],
                l.IsV2,
                l.CodecName)).ToList();
        }
        VoiceEngine.UpdateConferenceHostEndpoints(endpoints, _audioBridge, _bindLoopbackOnly);
    }

    private void BroadcastConferenceMembers()
    {
        List<CallLeg> legs;
        string? confId;
        List<ConfMember> members;

        lock (_sync)
        {
            if (!_isConferenceHost || _activeConfId is null) return;
            confId = _activeConfId;
            legs = _confHostLegs.Where(static l => l.IsV2).ToList();
            members = [new ConfMember(_localUuid, _localName)];
            foreach (var l in _confHostLegs)
            {
                members.Add(new ConfMember(l.PeerUuid, l.PeerName));
            }
            _remoteConfMembers = members;
        }

        var msg = new ConfMessage(confId, members, ProtocolConstants.ProtocolVersion);
        foreach (var l in legs)
        {
            l.Session?.SendAndForget(msg);
        }
    }

    private void HandleRemoteRejectOrBusy(CallLeg leg, CallEndReason reason)
    {
        lock (_sync)
        {
            if (_outgoingLeg?.CallId == leg.CallId)
            {
                _outgoingTimeoutCts?.Cancel();
                _outgoingLeg = null;
            }
            else if (_pendingConfDialLegs.Remove(leg))
            {
                leg.Session?.Close();
                PublishState();
                return;
            }
            else
            {
                return;
            }
        }

        leg.Session?.Close();
        LogHistory(leg, CallDirection.Outgoing, 0);
        ShowEndedState(leg.PeerName, reason);
    }

    private void HandleRemoteEndOrLeave(CallLeg leg)
    {
        lock (_sync)
        {
            if (_incomingLeg?.CallId == leg.CallId)
            {
                _incomingLeg = null;
                leg.Session?.Close();
                LogHistory(leg, CallDirection.Missed, 0);
                ShowEndedState(leg.PeerName, CallEndReason.Normal);
                return;
            }

            if (_waitingLeg?.CallId == leg.CallId)
            {
                _waitingLeg = null;
                leg.Session?.Close();
                LogHistory(leg, CallDirection.Missed, 0);
                PublishState();
                return;
            }

            if (_heldLeg?.CallId == leg.CallId)
            {
                _heldLeg = null;
                leg.Session?.Close();
                LogHistory(leg, leg.IsIncoming ? CallDirection.Incoming : CallDirection.Outgoing, CalcDurationSeconds(leg));
                PublishState();
                return;
            }

            if (_isConferenceHost)
            {
                _confHostLegs.Remove(leg);
                _pendingConfDialLegs.Remove(leg);
                leg.Session?.Close();
                LogHistory(leg, leg.IsIncoming ? CallDirection.Incoming : CallDirection.Outgoing, CalcDurationSeconds(leg), wasConf: true);

                if (_confHostLegs.Count == 0 && _pendingConfDialLegs.Count == 0)
                {
                    _activeLeg = null;
                    _isConferenceHost = false;
                    _activeConfId = null;
                    VoiceEngine.Stop();
                    ShowEndedState("Group Call", CallEndReason.Normal);
                    return;
                }

                _activeLeg = _confHostLegs.FirstOrDefault();
                SyncConferenceAudioMixer();
                BroadcastConferenceMembers();
                PublishState();
                return;
            }

            if (_activeLeg?.CallId == leg.CallId)
            {
                _activeLeg = null;
                _activeConfId = null;
                _remoteConfMembers = [];
                leg.Session?.Close();
                LogHistory(leg, leg.IsIncoming ? CallDirection.Incoming : CallDirection.Outgoing, CalcDurationSeconds(leg));

                if (_heldLeg is not null)
                {
                    _activeLeg = _heldLeg;
                    _heldLeg = null;
                    _isLocalHold = false;
                    _isRemoteHold = false;
                    _activeLeg.Session?.SendAndForget(new ResumeMessage(_activeLeg.CallId, ProtocolConstants.ProtocolVersion));
                    StartAudioForSingleLeg(_activeLeg);
                    PublishState();
                }
                else
                {
                    VoiceEngine.Stop();
                    ShowEndedState(leg.PeerName, CallEndReason.Normal);
                }
            }
        }
    }

    private void HandleSessionDisconnected(CallLeg leg)
    {
        var stillActive = false;
        lock (_sync)
        {
            stillActive = _activeLeg?.CallId == leg.CallId ||
                          _outgoingLeg?.CallId == leg.CallId ||
                          _incomingLeg?.CallId == leg.CallId ||
                          _heldLeg?.CallId == leg.CallId ||
                          _waitingLeg?.CallId == leg.CallId ||
                          _confHostLegs.Contains(leg) ||
                          _pendingConfDialLegs.Contains(leg);
        }

        if (stillActive)
        {
            HandleRemoteEndOrLeave(leg);
        }
    }

    private void ArmOutgoingTimeout(string callId)
    {
        var cts = CancellationTokenSource.CreateLinkedTokenSource(_rootCts.Token);
        var old = Interlocked.Exchange(ref _outgoingTimeoutCts, cts);
        old?.Cancel();
        old?.Dispose();

        _ = Task.Run(async () =>
        {
            try
            {
                await Task.Delay(ProtocolConstants.AnswerTimeoutMs, cts.Token).ConfigureAwait(false);
                CallLeg? leg;
                lock (_sync)
                {
                    leg = _outgoingLeg?.CallId == callId ? _outgoingLeg : null;
                    if (leg is null) return;
                    _outgoingLeg = null;
                }

                leg.Session?.SendAndForget(new EndMessage(callId, ProtocolConstants.ProtocolVersion));
                leg.Session?.CloseAfterDelay();
                LogHistory(leg, CallDirection.Outgoing, 0);
                ShowEndedState(leg.PeerName, CallEndReason.MissedTimeout);
            }
            catch (OperationCanceledException)
            {
                // Answered or cancelled before timeout
            }
        });
    }

    private async Task KeepaliveAndWatchdogLoopAsync(CancellationToken ct)
    {
        using var timer = new PeriodicTimer(TimeSpan.FromSeconds(2));
        var tick = 0;

        try
        {
            while (await timer.WaitForNextTickAsync(ct).ConfigureAwait(false))
            {
                tick++;
                var now = Environment.TickCount64;
                List<CallLeg> legs;
                CallLeg? singleActive;
                bool checkFirewall;

                lock (_sync)
                {
                    legs = CollectActiveLegsLocked();
                    singleActive = !_isConferenceHost && !_isLocalHold && !_isRemoteHold && _activeLeg?.IsRelayed == false
                        ? _activeLeg
                        : null;
                    checkFirewall = singleActive is not null && !_firewallBlockedHint;
                }

                if (tick % 2 == 0)
                {
                    var ts = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
                    foreach (var l in legs)
                    {
                        l.Session?.SendAndForget(new PingMessage(l.CallId, ts, ProtocolConstants.ProtocolVersion));
                    }
                }

                foreach (var l in legs)
                {
                    if (now - l.LastMessageAtMs >= ProtocolConstants.SignalingSilenceTimeoutMs)
                    {
                        _logger?.LogWarning("Signaling silence timeout ({Timeout}ms) on call {CallId}", ProtocolConstants.SignalingSilenceTimeoutMs, l.CallId);
                        TerminateLegWithEnd(l, CallEndReason.ConnectionLost, logHistory: true);
                        HandleRemoteEndOrLeave(l);
                    }
                }

                var stats = VoiceEngine.GetStatsSnapshot();
                foreach (var l in legs)
                {
                    LinkQualityTracker.UpdateFromActiveCall(l.PeerUuid, stats.PacketLossPercent, stats.JitterMs);
                }

                if (checkFirewall && singleActive is not null &&
                    VoiceEngine.IsFirewallLikelyBlockingInbound(now - singleActive.ConnectedAtMs))
                {
                    var triggerEvent = false;
                    var tryRelay = false;
                    lock (_sync)
                    {
                        if (!_firewallBlockedHint)
                        {
                            _firewallBlockedHint = true;
                            triggerEvent = true;
                            if (!_firewallRelayAttempted)
                            {
                                _firewallRelayAttempted = true;
                                tryRelay = true;
                            }
                        }
                    }

                    if (triggerEvent)
                    {
                        _logger?.LogWarning("Inbound UDP RX=0 after 5s while TX flowing; Windows Firewall likely blocking HomeLine");
                        FirewallBlockedDetected?.Invoke();
                        PublishState();
                    }

                    if (tryRelay)
                    {
                        _ = TryRelayFallbackAsync(singleActive, ct);
                    }
                }
            }
        }
        catch (OperationCanceledException)
        {
            // Shutdown
        }
    }

    private async Task TryRelayFallbackAsync(CallLeg directLeg, CancellationToken ct)
    {
        var relay = Discovery.FindRelayCandidate(directLeg.PeerUuid);
        if (relay is null)
        {
            return;
        }

        var session = await SignalingClient.ConnectAsync(relay.Ip, relay.Port, ProtocolConstants.DirectConnectTimeoutMs, _logger, ct)
            .ConfigureAwait(false);
        if (session is null)
        {
            return;
        }

        var localPort = VoiceEngine.PrepareUdpPort(directLeg.LocalAudioPort, _bindLoopbackOnly);
        var relayCallId = Guid.NewGuid().ToString("D");
        var relayLeg = new CallLeg
        {
            CallId = relayCallId,
            PeerUuid = directLeg.PeerUuid,
            PeerName = directLeg.PeerName,
            PeerIp = directLeg.PeerIp,
            LocalAudioPort = localPort,
            IsV2 = directLeg.IsV2,
            IsRelayed = true,
            BridgeName = relay.Name,
            Session = session,
            IsIncoming = false
        };

        AttachLegCallbacks(relayLeg);
        directLeg.Session?.SendAndForget(new EndMessage(directLeg.CallId, ProtocolConstants.ProtocolVersion));
        directLeg.Session?.CloseAfterDelay();

        lock (_sync)
        {
            if (_activeLeg?.CallId != directLeg.CallId)
            {
                session.Close();
                return;
            }
            _activeLeg = null;
            _outgoingLeg = relayLeg;
        }

        await session.SendAsync(new InviteMessage(
            _localUuid,
            _localName,
            localPort,
            relayCallId,
            CallCapabilities.DefaultV2,
            Via: relay.Uuid,
            TargetUuid: directLeg.PeerUuid), ct).ConfigureAwait(false);
        PublishState();
    }

    private void TerminateLegWithEnd(CallLeg leg, CallEndReason reason, bool logHistory, bool wasConf = false)
    {
        leg.Session?.SendAndForget(new EndMessage(leg.CallId, ProtocolConstants.ProtocolVersion));
        leg.Session?.CloseAfterDelay();
        if (logHistory)
        {
            LogHistory(leg, leg.IsIncoming ? CallDirection.Incoming : CallDirection.Outgoing, CalcDurationSeconds(leg), wasConf);
        }
    }

    private void LogHistory(CallLeg leg, CallDirection dir, int durationSec, bool wasConf = false)
    {
        CallLogged?.Invoke(new CallHistoryRecord(
            Guid.NewGuid().ToString("D"),
            leg.PeerUuid,
            leg.PeerName,
            leg.PeerIp,
            ProtocolConstants.TcpSignalingPort,
            dir,
            DateTimeOffset.UtcNow.ToUnixTimeMilliseconds(),
            Math.Max(0, durationSec),
            wasConf));
    }

    private static int CalcDurationSeconds(CallLeg leg)
    {
        if (leg.ConnectedAtMs <= 0) return 0;
        return Math.Max(0, (int)((Environment.TickCount64 - leg.ConnectedAtMs) / 1000));
    }

    private List<CallLeg> CollectActiveLegsLocked()
    {
        var list = new List<CallLeg>(4);
        if (_activeLeg is not null) list.Add(_activeLeg);
        if (_heldLeg is not null) list.Add(_heldLeg);
        foreach (var l in _confHostLegs)
        {
            if (!list.Contains(l)) list.Add(l);
        }
        return list;
    }

    private void ShowEndedState(string peerName, CallEndReason reason)
    {
        lock (_sync)
        {
            _endedPeerName = peerName;
            _endReason = reason;
            _isLocalRecording = false;
            _isRemoteRecording = false;
            _isLocalHold = false;
            _isRemoteHold = false;
            _isMuted = false;
            _firewallBlockedHint = false;
        }

        PublishState();

        var cts = CancellationTokenSource.CreateLinkedTokenSource(_rootCts.Token);
        var old = Interlocked.Exchange(ref _endedResetCts, cts);
        old?.Cancel();
        old?.Dispose();

        _ = Task.Run(async () =>
        {
            try
            {
                await Task.Delay(2_000, cts.Token).ConfigureAwait(false);
                lock (_sync)
                {
                    if (_endReason == reason)
                    {
                        _endReason = null;
                        _endedPeerName = null;
                    }
                }
                PublishState();
            }
            catch (OperationCanceledException)
            {
                // Ignored if a new call starts
            }
        });
    }

    private void PublishState()
    {
        CallStateChanged?.Invoke(SnapshotState());
    }

    public void Dispose()
    {
        try { _rootCts.Cancel(); } catch { }
        VoiceEngine.Dispose();
        Discovery.Dispose();
        SignalingServer.Dispose();
        RelayBridge.StopAll();
        _outgoingTimeoutCts?.Dispose();
        _endedResetCts?.Dispose();
        _rootCts.Dispose();
    }
}
