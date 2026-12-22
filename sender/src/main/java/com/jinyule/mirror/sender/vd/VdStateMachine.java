package com.jinyule.mirror.sender.vd;

/**
 * 虚拟屏源的生命周期，纯逻辑（单测见 VdStateMachineTest）。调用方在同一个线程上驱动。
 *
 * <pre>
 * IDLE ──connect──▶ CONNECTING ──serviceConnected──▶ READY ──displayCreated──▶ DISPLAY ──appStarted──▶ RUNNING
 *   ▲                    │                              ▲                         │                      │
 *   │                 failure                           └──────stopped──── STOPPING ◀──────stop─────────┘
 *   └──── connect ── FAILED ◀── serviceDied / failure（任何未关闭状态）           close ──▶ CLOSED（终态）
 * </pre>
 */
public final class VdStateMachine {
    public enum State { IDLE, CONNECTING, READY, DISPLAY, RUNNING, STOPPING, FAILED, CLOSED }

    public enum Event { CONNECT, SERVICE_CONNECTED, DISPLAY_CREATED, APP_STARTED, STOP, STOPPED, SERVICE_DIED, FAILURE, CLOSE }

    private State state = State.IDLE;
    private VdError lastError;

    public State state() {
        return state;
    }

    /** 最近一次进入 FAILED 的原因。 */
    public VdError lastError() {
        return lastError;
    }

    /** 事件在当前状态下不合法时返回 null（不改变状态）。 */
    public static State next(State s, Event e) {
        if (s == State.CLOSED) return null;
        switch (e) {
            case CLOSE:
                return State.CLOSED;
            case SERVICE_DIED:
            case FAILURE:
                return State.FAILED;
            case CONNECT:
                return s == State.IDLE || s == State.FAILED ? State.CONNECTING : null;
            case SERVICE_CONNECTED:
                return s == State.CONNECTING ? State.READY : null;
            case DISPLAY_CREATED:
                return s == State.READY ? State.DISPLAY : null;
            case APP_STARTED:
                return s == State.DISPLAY || s == State.RUNNING ? State.RUNNING : null;
            case STOP:
                return s == State.DISPLAY || s == State.RUNNING ? State.STOPPING : null;
            case STOPPED:
                return s == State.STOPPING ? State.READY : null;
            default:
                return null;
        }
    }

    /** 处理事件；合法时改变状态并返回 true。 */
    public boolean on(Event e) {
        return on(e, null);
    }

    public boolean on(Event e, VdError error) {
        State n = next(state, e);
        if (n == null) return false;
        state = n;
        if (n == State.FAILED) lastError = error != null ? error : (e == Event.SERVICE_DIED ? VdError.SERVICE_DIED : VdError.UNKNOWN);
        return true;
    }

    /** 有虚拟屏（可以绑 Surface、启动 App、注入输入）。 */
    public boolean hasDisplay() {
        return state == State.DISPLAY || state == State.RUNNING;
    }

    /** 服务已连上、可以下发命令。 */
    public boolean serviceUsable() {
        return state == State.READY || state == State.DISPLAY || state == State.RUNNING || state == State.STOPPING;
    }
}
