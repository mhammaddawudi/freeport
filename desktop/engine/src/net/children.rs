//! Ties Freeport's helper processes (Psiphon, Tor, Xray) to its own life.
//!
//! `kill_on_drop` only works when Freeport shuts down cleanly. After a crash,
//! a forced close or a stop from Task Manager, a Psiphon was left behind
//! holding its data folder locked, and every new one exited within seconds
//! until it was killed by hand. On Windows each child joins a job object
//! that kills its members when Freeport's handle to it closes, however
//! Freeport ends. Elsewhere this does nothing; the pid file covers it.

use tokio::process::Child;

#[cfg(windows)]
mod job {
    use std::sync::OnceLock;
    use windows_sys::Win32::Foundation::{CloseHandle, HANDLE};
    use windows_sys::Win32::System::JobObjects::{
        AssignProcessToJobObject, CreateJobObjectW, JobObjectExtendedLimitInformation, SetInformationJobObject,
        JOBOBJECT_EXTENDED_LIMIT_INFORMATION, JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE,
    };

    /// The job's handle, kept open for the life of the process on purpose.
    struct Job(HANDLE);
    // SAFETY: a job handle is a kernel handle usable from any thread.
    unsafe impl Send for Job {}
    unsafe impl Sync for Job {}

    static JOB: OnceLock<Option<Job>> = OnceLock::new();

    fn handle() -> Option<HANDLE> {
        JOB.get_or_init(|| {
            // SAFETY: plain Win32 calls on a handle created and owned here.
            unsafe {
                let job = CreateJobObjectW(std::ptr::null(), std::ptr::null());
                if job.is_null() {
                    return None;
                }
                let mut info: JOBOBJECT_EXTENDED_LIMIT_INFORMATION = std::mem::zeroed();
                info.BasicLimitInformation.LimitFlags = JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE;
                let set = SetInformationJobObject(
                    job,
                    JobObjectExtendedLimitInformation,
                    &info as *const _ as *const core::ffi::c_void,
                    std::mem::size_of::<JOBOBJECT_EXTENDED_LIMIT_INFORMATION>() as u32,
                );
                if set == 0 {
                    CloseHandle(job);
                    return None;
                }
                Some(Job(job))
            }
        })
        .as_ref()
        .map(|job| job.0)
    }

    pub fn bind(process: HANDLE) -> bool {
        let Some(job) = handle() else { return false };
        // SAFETY: `process` is the live handle of a child this process spawned.
        unsafe { AssignProcessToJobObject(job, process) != 0 }
    }
}

/// Makes `child` end when Freeport ends, crash included. Best effort: a
/// child that cannot join is still stopped by the usual paths.
pub fn bind(child: &Child, name: &str) {
    #[cfg(windows)]
    {
        let joined = child.raw_handle().is_some_and(|handle| job::bind(handle as _));
        if !joined {
            log::debug!(target: "freeport", "[-] {name} could not be tied to Freeport's lifetime");
        }
    }
    #[cfg(not(windows))]
    let _ = (child, name);
}
