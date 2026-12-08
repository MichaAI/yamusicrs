//! Android scheduling hints for threads exclusively owned by the audio and analysis paths.

fn request_nice(priority: libc::c_int) -> std::io::Result<()> {
    // SAFETY: on Android PRIO_PROCESS with id 0 sets the current Linux thread's nice value.
    if unsafe { libc::setpriority(libc::PRIO_PROCESS, 0, priority) } == 0 {
        Ok(())
    } else {
        Err(std::io::Error::last_os_error())
    }
}

pub(super) fn playback_decoder_priority() {
    // Audio priority can require platform privileges. Try the ordinary foreground
    // display priority next, then leave the decoder schedulable at its inherited nice.
    if request_nice(-16).or_else(|_| request_nice(-4)).is_err() {
        tracing::debug!("Android не повысил приоритет декодера");
    }
}

/// Call on a dedicated Android worker before analysis so its child workers inherit the hint.
pub fn background_work_priority() {
    if let Err(error) = request_nice(10) {
        tracing::debug!(%error, "Не удалось понизить приоритет анализа");
    }
}
