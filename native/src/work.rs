//! Splitting one picture or one file between a few threads.
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Mutex;

/// Little cores take part too: work is handed out piece by piece.
pub fn threads(most: usize) -> usize {
    std::thread::available_parallelism().map_or(1, |n| n.get()).min(most)
}

/// Runs `work` for every item. A worker keeps what `open` gave it between items.
/// The first failure stops the rest.
pub fn each<T: Send, S>(
    items: Vec<T>, threads: usize, open: impl Fn() -> S + Sync, work: impl Fn(&mut S, T) -> bool + Sync,
) -> bool {
    let count = threads.min(items.len());
    let good = AtomicBool::new(true);
    let queue = Mutex::new(items.into_iter());
    let run = || {
        let mut state = open();
        while good.load(Ordering::Relaxed) {
            let next = queue.lock().unwrap_or_else(|it| it.into_inner()).next();
            let Some(item) = next else { break };
            if !work(&mut state, item) {
                good.store(false, Ordering::Relaxed);
            }
        }
    };
    if count <= 1 {
        run();
    } else {
        std::thread::scope(|scope| {
            for _ in 1..count {
                scope.spawn(run);
            }
            run();
        });
    }
    good.into_inner()
}
