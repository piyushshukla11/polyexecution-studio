#ifndef SANDBOX_H
#define SANDBOX_H

#define _GNU_SOURCE

#define PES_MAX_STDIN_BYTES (64U * 1024U)

#include <sys/types.h>
#include <sys/wait.h>
#include <sys/resource.h>
#include <sys/time.h>
#include <unistd.h>
#include <fcntl.h>
#include <poll.h>
#include <time.h>
#include <stdio.h>
#include <stdlib.h>
#include <stdint.h>
#include <stdbool.h>
#include <errno.h>
#include <string.h>

/* Setup stages for error reporting between child and parent */
typedef enum {
    SETUP_STAGE_OK = 0,
    SETUP_STAGE_SETSID,
    SETUP_STAGE_DUP2_STDOUT,
    SETUP_STAGE_DUP2_STDERR,
    SETUP_STAGE_CLOSE_FDS,
    SETUP_STAGE_SETRLIMIT_CPU,
    SETUP_STAGE_SETRLIMIT_AS,
    SETUP_STAGE_SETRLIMIT_FSIZE,
    SETUP_STAGE_SETRLIMIT_CORE,
    SETUP_STAGE_SETRLIMIT_NOFILE,
    SETUP_STAGE_EXECVE,
    SETUP_STAGE_CGROUP_CREATE,
    SETUP_STAGE_CGROUP_ATTACH,
    SETUP_STAGE_CGROUP_RELEASE,
    SETUP_STAGE_USERNS_CREATE,
    SETUP_STAGE_UID_MAP,
    SETUP_STAGE_GID_MAP,
    SETUP_STAGE_NAMESPACES,
    SETUP_STAGE_ROOTFS,
    SETUP_STAGE_PROCFS,
    SETUP_STAGE_CAPABILITY_DROP,
    SETUP_STAGE_NNP,
    SETUP_STAGE_SECCOMP,
    SETUP_STAGE_SUPERVISOR,
    SETUP_STAGE_PHASE2_ISOLATION,
    SETUP_STAGE_WORKSPACE,
    SETUP_STAGE_PROCFS_MOUNT,
    SETUP_STAGE_OLDROOT_UMOUNT,
    SETUP_STAGE_OLDROOT_RMDIR,
    SETUP_STAGE_PROCFS_CHDIR
} setup_stage_t;

/* Binary record transmitted over err_pipe on failure */
typedef struct {
    int32_t stage;  /* setup_stage_t */
    int32_t errnum; /* errno */
} setup_error_t;

/*
 * Execution status classifications.
 * Note on OK vs RUNTIME_ERROR vs SANDBOX_ERROR:
 * In accordance with docs/02_ARCHITECTURE.md:
 * - STATUS_OK: Target executed and terminated normally with exit code 0.
 * - STATUS_RUNTIME_ERROR: Target terminated with a non-zero exit code (e.g. 7, 127)
 *   or uncaught signal (e.g. SIGABRT, SIGFPE, or SIGSEGV without meeting memory heuristic).
 * - STATUS_SETUP_ERROR: Target binary failed to exec (e.g. binary not found), reported as
 *   SANDBOX_ERROR with diagnostic stage/errno in stderr.
 *
 * Note on MEMORY_LIMIT vs RUNTIME_ERROR:
 * In POSIX, setrlimit(RLIMIT_AS) causes allocation failure rather than an explicit kernel
 * OOM signal. When a process terminates with SIGSEGV, the runner uses an explicit resident
 * memory heuristic (peak RSS >= 80% of rlimit_as_bytes) to classify as MEMORY_LIMIT;
 * otherwise it remains RUNTIME_ERROR.
 *
 * Note on TIMEOUT:
 * Covers both wall-clock deadline expiration and RLIMIT_CPU exhaustion (signal 24 SIGXCPU).
 */
typedef enum {
    STATUS_OK = 0,
    STATUS_RUNTIME_ERROR,
    STATUS_TIMEOUT,
    STATUS_OUTPUT_LIMIT_EXCEEDED,
    STATUS_SETUP_ERROR,
    STATUS_SETUP_PROTOCOL_ERROR,
    STATUS_INDETERMINATE_SETUP_STATUS,
    STATUS_RUNNER_CHILD_LOST,
    STATUS_RUNNER_INTERNAL_ERROR
} sandbox_status_t;

/* Configuration parameters */
typedef struct {
    const char *job_id;        /* optional job identifier */
    uint32_t timeout_ms;       /* e.g. 2000 ms wall timeout */
    uint32_t rlimit_cpu_soft;  /* e.g. 1 s */
    uint32_t rlimit_cpu_hard;  /* e.g. 2 s */
    uint64_t rlimit_as_bytes;  /* e.g. 128 MiB = 128 * 1024 * 1024 */
    uint64_t memory_max_bytes; /* cgroup v2 memory.max (physical memory ceiling), e.g. 128 MiB */
    uint64_t rlimit_fsize;     /* e.g. 1 MiB = 1024 * 1024 */
    uint32_t rlimit_nofile;    /* e.g. 64 */
    size_t   max_output_bytes; /* e.g. 64 KiB = 64 * 1024 */
    const char *const *target_args; /* optional argv entries after argv[0] */
    size_t target_argc;
    const char *stdin_data;         /* bounded request bytes forwarded to target stdin */
    size_t stdin_len;
    int workspace_source_fd;        /* validated source opened from the private worker workspace, or -1 */
    const char *workspace_source_name; /* fixed leaf copied into private /workspace, or NULL */
    int artifact_output_fd;          /* exclusive worker artifact file, or -1 */
    const char *workspace_artifact_name; /* fixed leaf copied from private /workspace, or NULL */
} sandbox_config_t;

/* Execution results */
typedef struct {
    sandbox_status_t status;
    int exit_code;
    int signal;
    uint32_t wall_ms;
    uint32_t cpu_ms;
    uint64_t peak_memory_kb;
    char *stdout_buf;
    size_t stdout_len;
    size_t stdout_cap;
    bool stdout_truncated;
    char *stderr_buf;
    size_t stderr_len;
    size_t stderr_cap;
    bool stderr_truncated;
    setup_error_t setup_err;
} sandbox_result_t;

/* Default configuration helper */
void sandbox_config_init_default(sandbox_config_t *cfg);

/* Free heap buffers inside result */
void sandbox_result_cleanup(sandbox_result_t *res);

/* Run target binary with given configuration */
int run_sandbox_with_config(const char *binary_path, const sandbox_config_t *cfg, sandbox_result_t *res);

/* Emit JSON result matching ExecuteResponse schema in docs/02_ARCHITECTURE.md */
void sandbox_result_print_json(FILE *out, const sandbox_result_t *res, const char *job_id, const sandbox_config_t *cfg);

/* Backward-compatible runner */
int run_sandbox(const char *binary_path);

#endif /* SANDBOX_H */
