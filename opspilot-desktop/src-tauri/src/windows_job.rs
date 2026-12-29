//! Windows Job Object 绑定：确保桌面主进程崩溃或退出时内核自动回收本地后端 JVM，不留孤儿进程。

#[cfg(windows)]
mod imp {
    use std::ffi::c_void;
    use std::mem::{size_of, zeroed};
    use std::ptr::null_mut;
    use std::sync::Mutex;

    const JOB_OBJECT_EXTENDED_LIMIT_INFORMATION: i32 = 9;
    const JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE: u32 = 0x0000_2000;
    const PROCESS_SET_QUOTA: u32 = 0x0100;
    const PROCESS_TERMINATE: u32 = 0x0001;

    #[repr(C)]
    struct JobObjectBasicLimitInformation {
        per_process_user_time_limit: i64,
        per_job_user_time_limit: i64,
        limit_flags: u32,
        minimum_working_set_size: usize,
        maximum_working_set_size: usize,
        active_process_limit: u32,
        affinity: usize,
        priority_class: u32,
        scheduling_class: u32,
    }

    #[repr(C)]
    struct IoCounters {
        read_operation_count: u64,
        write_operation_count: u64,
        other_operation_count: u64,
        read_transfer_count: u64,
        write_transfer_count: u64,
        other_transfer_count: u64,
    }

    #[repr(C)]
    struct JobObjectExtendedLimitInformation {
        basic_limit_information: JobObjectBasicLimitInformation,
        io_info: IoCounters,
        process_memory_limit: usize,
        job_memory_limit: usize,
        peak_process_memory_used: usize,
        peak_job_memory_used: usize,
    }

    #[link(name = "kernel32")]
    extern "system" {
        fn CreateJobObjectW(lp_job_attributes: *mut c_void, lp_name: *const u16) -> *mut c_void;
        fn SetInformationJobObject(
            h_job: *mut c_void,
            job_object_information_class: i32,
            lp_job_object_information: *const c_void,
            cb_job_object_information_length: u32,
        ) -> i32;
        fn AssignProcessToJobObject(h_job: *mut c_void, h_process: *mut c_void) -> i32;
        fn TerminateJobObject(h_job: *mut c_void, u_exit_code: u32) -> i32;
        fn OpenProcess(dw_desired_access: u32, b_inherit_handle: i32, dw_process_id: u32) -> *mut c_void;
        fn CloseHandle(h_object: *mut c_void) -> i32;
    }

    static JOB_HANDLE: Mutex<usize> = Mutex::new(0);

    fn ensure_job_handle() -> Result<*mut c_void, String> {
        let mut guard = JOB_HANDLE.lock().map_err(|_| "Job Object 锁异常".to_string())?;
        if *guard != 0 {
            return Ok(*guard as *mut c_void);
        }
        unsafe {
            let job = CreateJobObjectW(null_mut(), null_mut());
            if job.is_null() {
                return Err("无法创建 Windows Job Object".to_string());
            }
            let mut info: JobObjectExtendedLimitInformation = zeroed();
            info.basic_limit_information.limit_flags = JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE;
            let ok = SetInformationJobObject(
                job,
                JOB_OBJECT_EXTENDED_LIMIT_INFORMATION,
                &info as *const _ as *const c_void,
                size_of::<JobObjectExtendedLimitInformation>() as u32,
            );
            if ok == 0 {
                CloseHandle(job);
                return Err("无法设置 Job Object 自动回收属性".to_string());
            }
            *guard = job as usize;
            Ok(job)
        }
    }

    pub fn attach_child_pid(pid: u32) -> Result<(), String> {
        let job = ensure_job_handle()?;
        unsafe {
            let proc_handle = OpenProcess(PROCESS_SET_QUOTA | PROCESS_TERMINATE, 0, pid);
            if proc_handle.is_null() {
                return Err("无法打开子进程句柄以绑定 Job Object".to_string());
            }
            let assigned = AssignProcessToJobObject(job, proc_handle);
            CloseHandle(proc_handle);
            if assigned == 0 {
                return Err("无法将后端进程绑定到 Job Object".to_string());
            }
        }
        Ok(())
    }

    pub fn terminate_and_close() {
        let Ok(mut guard) = JOB_HANDLE.lock() else {
            return;
        };
        if *guard == 0 {
            return;
        }
        let job = *guard as *mut c_void;
        *guard = 0;
        unsafe {
            let _ = TerminateJobObject(job, 0);
            let _ = CloseHandle(job);
        }
    }
}

#[cfg(not(windows))]
mod imp {
    pub fn attach_child_pid(_pid: u32) -> Result<(), String> {
        Ok(())
    }

    pub fn terminate_and_close() {}
}

pub use imp::{attach_child_pid, terminate_and_close};
