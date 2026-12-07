#[cfg(windows)]
#[path = "../../local_tasks/protocol.rs"]
mod protocol;

#[cfg(windows)]
mod stdio;

#[cfg(windows)]
fn main() {
    if let Err(error) = stdio::run() {
        eprintln!("ccgui-task-mcp: {error}");
        std::process::exit(1);
    }
}

#[cfg(not(windows))]
fn main() {
    eprintln!("CC GUI local tasks require Windows.");
    std::process::exit(1);
}
