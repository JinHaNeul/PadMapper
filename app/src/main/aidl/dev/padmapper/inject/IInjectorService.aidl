// Runs inside the Shizuku UserService process (shell uid). Deliberately narrow: the only
// side effect it can produce is InputManager.injectInputEvent() of touchscreen MotionEvents.
package dev.padmapper.inject;

interface IInjectorService {
    // Reserved by Shizuku: called by the Shizuku server when the service is unbound/removed.
    void destroy() = 16777114;

    // Ask the service process to exit.
    void exit() = 1;

    // Resolve the injection path. Returns e.g. "InputManagerGlobal" or "error: ...".
    String probe() = 2;

    // Inject a batch of touchscreen MotionEvents, in order.
    //   actions[i]        full MotionEvent action (ACTION_DOWN, ACTION_POINTER_DOWN | index<<8, ...)
    //   pointerCounts[i]  number of pointers in event i
    //   pointerIds        flattened pointer ids for all events
    //   coords            flattened x,y pairs for all events (2 floats per pointer)
    //   downTimes[i]      gesture downTime (uptimeMillis) for event i
    // Returns the number of events injected; on failure a negative code (see lastError()).
    int injectBatch(in int[] actions, in int[] pointerCounts, in int[] pointerIds,
                    in float[] coords, in long[] downTimes) = 3;

    // Last error text (exception class + message only; no event contents).
    String lastError() = 4;
}
