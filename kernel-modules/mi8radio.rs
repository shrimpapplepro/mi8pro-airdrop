//! mi8radio: two things AirDrop mode needs that a shell script can't do.
//!
//!   mi8radio load FILE.ko [parameter=value ...]
//!       Loads a kernel module, or sets its parameters if it's loaded.
//!   mi8radio width IFACE CHANNEL 20|40|80
//!       Sets how wide the monitor listens.
//!
//! No crates: rustc alone builds it (build.sh).

use std::ffi::{CString, c_char, c_int, c_long, c_ulong};
use std::io::{self, BufRead, BufReader, Error, ErrorKind};
use std::path::Path;
use std::process::ExitCode;
use std::{env, fs};

unsafe extern "C" {
    fn syscall(number: c_long, ...) -> c_long;
    fn socket(domain: c_int, kind: c_int, protocol: c_int) -> c_int;
    fn ioctl(fd: c_int, request: c_int, ...) -> c_int;
}

/// `init_module` on arm64.
const SYS_INIT_MODULE: c_long = 105;
/// Where this kernel is linked. It runs that plus a random offset.
const LINKED_AT: u64 = 0xffff_ff80_0808_0000;
const KPTR_RESTRICT: &str = "/proc/sys/kernel/kptr_restrict";

fn bad(what: &str) -> Error {
    Error::new(ErrorKind::InvalidData, what)
}

/// How far from `LINKED_AT` the kernel runs.
fn kernel_offset() -> io::Result<u64> {
    let restrict = fs::read_to_string(KPTR_RESTRICT)?;
    fs::write(KPTR_RESTRICT, "0")?;
    let text = (|| {
        for line in BufReader::new(fs::File::open("/proc/kallsyms")?).lines() {
            let line = line?;
            let mut words = line.split_ascii_whitespace();
            if let (Some(at), Some(_), Some("_text")) = (words.next(), words.next(), words.next()) {
                return u64::from_str_radix(at, 16).map_err(|_| bad("odd address of _text"));
            }
        }
        Err(bad("the kernel doesn't list _text"))
    })();
    fs::write(KPTR_RESTRICT, restrict.trim())?;
    match text? {
        0 => Err(bad("the kernel hides its addresses")),
        at => Ok(at.wrapping_sub(LINKED_AT)),
    }
}

fn number<const N: usize>(file: &[u8], at: usize) -> io::Result<[u8; N]> {
    file.get(at..at + N)
        .and_then(|b| b.try_into().ok())
        .ok_or_else(|| bad("the module is cut short"))
}

/// Shifts the module's version checksums by the kernel's offset. Linked with
/// LLVM's linker, this kernel relocates its own checksums as if they were
/// addresses, so an unchanged module never matches. Every one of them must
/// still match after this: it only undoes the shift.
fn shift_checksums(file: &mut [u8], offset: u64) -> io::Result<usize> {
    let word = |file: &[u8], at| number::<8>(file, at).map(|b| u64::from_le_bytes(b) as usize);
    let half = |file: &[u8], at| number::<2>(file, at).map(|b| u16::from_le_bytes(b) as usize);
    if file.get(..5) != Some(b"\x7fELF\x02") {
        return Err(bad("not a kernel module"));
    }
    let (sections, count, names) = (word(file, 40)?, half(file, 60)?, half(file, 62)?);
    let names = word(file, sections + 64 * names + 24)?;
    for i in 0..count {
        let header = sections + 64 * i;
        let name = names + u32::from_le_bytes(number(file, header)?) as usize;
        if file.get(name..name + 11) != Some(b"__versions\0") {
            continue;
        }
        let (at, size) = (word(file, header + 24)?, word(file, header + 32)?);
        for entry in (at..at + size).step_by(64) {
            let sum = u64::from_le_bytes(number(file, entry)?).wrapping_sub(offset);
            file[entry..entry + 8].copy_from_slice(&sum.to_le_bytes());
        }
        return Ok(size / 64);
    }
    Err(bad("the module has no version checksums"))
}

fn load(path: &str, parameters: &[String]) -> io::Result<()> {
    let name = Path::new(path)
        .file_stem()
        .and_then(|s| s.to_str())
        .ok_or_else(|| bad("odd file name"))?;
    let loaded = Path::new("/sys/module").join(name);
    if loaded.exists() {
        for p in parameters {
            let (name, value) = p.split_once('=').ok_or_else(|| bad("not parameter=value"))?;
            fs::write(loaded.join("parameters").join(name), value)?;
        }
        println!("{name} was loaded already");
        return Ok(());
    }
    let mut file = fs::read(path)?;
    let offset = kernel_offset()?;
    let sums = shift_checksums(&mut file, offset)?;
    let parameters = CString::new(parameters.join(" "))?;
    // SAFETY: the kernel copies `file.len()` bytes and the string.
    let failed = unsafe {
        syscall(
            SYS_INIT_MODULE,
            file.as_ptr(),
            file.len() as c_ulong,
            parameters.as_ptr() as *const c_char,
        )
    } != 0;
    if failed {
        return Err(Error::last_os_error());
    }
    println!("{name} is loaded ({sums} checksums)");
    Ok(())
}

/// qcacld's `iwpriv <iface> setMonChan <channel> <width>`.
fn width(iface: &str, channel: &str, mhz: &str) -> io::Result<()> {
    const PRIVATE_THREE_INTS: c_int = 0x8be0 + 28;
    const SET_MONITOR_CHANNEL: i32 = 23;
    let channel: i32 = channel.parse().map_err(|_| bad("odd channel"))?;
    let width: i32 = match mhz {
        "20" => 0,
        "40" => 1,
        "80" => 2,
        _ => return Err(bad("the width is 20, 40 or 80")),
    };
    if iface.len() > 15 {
        return Err(bad("odd interface name"));
    }
    let mut request = [0u8; 32];
    request[..iface.len()].copy_from_slice(iface.as_bytes());
    for (i, n) in [SET_MONITOR_CHANNEL, channel, width].into_iter().enumerate() {
        request[16 + 4 * i..20 + 4 * i].copy_from_slice(&n.to_le_bytes());
    }
    // SAFETY: a plain datagram socket, and a request of an iwreq's size. The
    // process ends right after, which closes the socket.
    unsafe {
        let fd = socket(2, 2, 0);
        if fd < 0 || ioctl(fd, PRIVATE_THREE_INTS, request.as_mut_ptr()) < 0 {
            return Err(Error::last_os_error());
        }
    }
    Ok(())
}

fn main() -> ExitCode {
    let args: Vec<String> = env::args().skip(1).collect();
    let words: Vec<&str> = args.iter().map(String::as_str).collect();
    let result = match words[..] {
        ["load", path, ..] => load(path, &args[2..]).map_err(|e| format!("{path}: {e}")),
        ["width", iface, channel, mhz] => {
            width(iface, channel, mhz).map_err(|e| format!("{iface}: {e}"))
        }
        _ => Err("usage: mi8radio load FILE.ko [parameter=value ...] | width IFACE CHANNEL 20|40|80".into()),
    };
    match result {
        Ok(()) => ExitCode::SUCCESS,
        Err(e) => {
            eprintln!("mi8radio: {e}");
            ExitCode::FAILURE
        }
    }
}
