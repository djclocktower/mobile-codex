# Optional Linux environment

## Installation and use

In **Settings → Tools → Linux environment**, press **Install**. A pinned ARM64 distribution of Arch Linux ARM is downloaded, verified and extracted. Once an actual PRoot execution check also passes, **Use Linux environment** can be turned on. An app update alone never downloads it or automatically enables running Linux.

- Download: 151,744,988 bytes, about 152 MB.
- Free space before installation: about 1.62 GB is checked, covering the archive, the extraction limit and working headroom. The screen shows the device's actual remaining space.
- The APK only adds a small PRoot launcher for Android and setup code. It does not include the Linux root file system.
- Installation can be cancelled while in progress or retried after a failure. An incomplete installation is never shown as a usable environment.
- Turning use off returns to the existing Android developer tools. Linux packages and home files are kept.
- **Remove Linux environment** deletes the packages and home inside Linux. Project folders that were linked to `/workspace` are not deleted.

When enabled, the app terminal links the current project to `/workspace` in Linux. You can check the environment with the following commands.

```sh
uname -m
pwd
cat /etc/arch-release
```

Codex runs it with the existing shell tools as follows. No separate approval-free execution tool is added, and the existing task approval settings apply.

```sh
mc-linux status
mc-linux -- /bin/bash -lc 'pwd && command -v python && command -v gcc'
```

`mc-linux` links the current folder of the calling shell. Install the developer tools you need inside Linux. Do not assume every developer tool is installed by default.

## Compatibility scope

- For ARM64 devices running Android 10 or later. No separate kernel or virtual machine is installed.
- PRoot runs Linux user space within Android permissions. It does not provide Android root access or an independent security sandbox.
- It is not an environment that supports x86 or Windows executables, systemd and kernel services, or every desktop app. System V shared memory in the current bundle also has limitations.
- Execution and symbolic link restrictions on shared storage still apply. Builds that need those features use a work folder inside the app.
- The app terminal provides commands and output streams. It does not provide a full-screen interactive terminal or PTY.
- The Linux home and packages are in app-private storage. Existing Codex login and Git credential files are not automatically copied into the Linux home.
- Linux's default DNS servers are `1.1.1.1` and `8.8.8.8`. On networks that do not allow those DNS servers, configure `/etc/resolv.conf` inside Linux to match the network.
- Model inference still requires an online connection.

## Implementation and verification

`LinuxRuntime.java` manages the install state, explicit enabling, download and cancellation. The root file system URL, compressed size, SHA-256 and maximum extracted size are pinned in `assets/linux/manifest.json`. `runtime.py` extracts the verified archive into a separate staging folder and checks for path traversal, writes through links, special files and the size limit. After the installation check, the staging folder is swapped in atomically.

PRoot and the loader are placed in `nativeLibraryDir`, which Android installs from the APK. After the launch script is started through the existing Android Python, the Android dynamic loader and Python environment are not passed on when entering PRoot. When a prepared Linux Codex runtime is selected, the Linux app-server can be used for normal starts that do not use voice or Live remote connections. When no selected Linux executable exists, or when starting with a voice or Live remote connection, the existing Android app-server is used.

The separator in `mc-linux -- <command>` is consumed by the app launcher. PRoot does not support a separate `--`, so the command to run is passed directly after the options. Arguments and separators after the command are kept as they are.

`python3 -m unittest discover -s tests -p test_linux_runtime.py -v` also checks the argument handling, loader and execution paths of the actual installed binaries in an Android environment where `MC_LINUX_PROOT` and `MC_LINUX_LOADER` are set. This test uses the executables included in the app and does not install or enable Linux. Normal CI skips only this device-specific check.

GitHub Actions runs the JS, Python and Android unit tests, UI layout, the Android build and Lint. These checks do not replace installing Linux and running commands on a real Android device. The physical device check order is install → turn use on → terminal `uname -m`/`pwd` → Codex `mc-linux status` → turn use off → check the existing Android terminal. Run the removal test when the Linux home contains no files you need.
