/// Longest error message kept, in bytes, without the trailing NUL.
const MAX_ERROR_MESSAGE_LEN: usize = 1024;

/// NUL-terminated text of the last failure, read by JS after a failed call.
pub(super) struct ErrorMessage(Vec<u8>);

impl ErrorMessage {
    pub(super) const fn new() -> Self {
        Self(Vec::new())
    }

    pub(super) fn clear(&mut self) {
        self.0.clear();
    }

    pub(super) fn set(&mut self, message: &str) {
        let mut end = message.len().min(MAX_ERROR_MESSAGE_LEN);
        while !message.is_char_boundary(end) {
            end -= 1;
        }
        self.0.clear();
        // NUL bytes become spaces: JS reads up to the first NUL and would cut the message.
        self.0.extend(
            message.as_bytes()[..end]
                .iter()
                .map(|&b| if b == 0 { b' ' } else { b }),
        );
        self.0.push(0);
    }

    /// Keeps the first message: a later panic in the same call, such as one
    /// raised while the first unwinds, must not hide the original cause.
    pub(super) fn record(&mut self, message: &str) {
        if self.0.is_empty() {
            self.set(message);
        }
    }

    pub(super) fn as_ptr(&self) -> *const u8 {
        if self.0.is_empty() {
            std::ptr::null()
        } else {
            self.0.as_ptr()
        }
    }
}

/// Builds the panic text, e.g. `index out of bounds (src/shapes.rs:12:5)`.
pub(super) fn describe_panic(
    payload: Option<&str>,
    location: Option<&std::panic::Location>,
) -> String {
    let payload = payload.unwrap_or("Box<dyn Any>");
    match location {
        Some(loc) => format!(
            "{} ({}:{}:{})",
            payload,
            loc.file(),
            loc.line(),
            loc.column()
        ),
        None => payload.to_string(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn text(message: &ErrorMessage) -> &str {
        let bytes = &message.0;
        assert_eq!(bytes.last(), Some(&0), "message must end with a NUL");
        std::str::from_utf8(&bytes[..bytes.len() - 1]).unwrap()
    }

    #[test]
    fn empty_message_reads_as_null() {
        let message = ErrorMessage::new();
        assert!(message.as_ptr().is_null());
    }

    #[test]
    fn set_message_is_nul_terminated() {
        let mut message = ErrorMessage::new();
        message.set("[Critical] boom");
        assert!(!message.as_ptr().is_null());
        assert_eq!(text(&message), "[Critical] boom");
    }

    #[test]
    fn set_overwrites_previous_message() {
        let mut message = ErrorMessage::new();
        message.set("first");
        message.set("second");
        assert_eq!(text(&message), "second");
    }

    #[test]
    fn record_keeps_first_message() {
        let mut message = ErrorMessage::new();
        message.record("index out of bounds");
        message.record("panic in a function that cannot unwind");
        assert_eq!(text(&message), "index out of bounds");
    }

    #[test]
    fn clear_allows_a_new_record() {
        let mut message = ErrorMessage::new();
        message.record("first");
        message.clear();
        assert!(message.as_ptr().is_null());
        message.record("second");
        assert_eq!(text(&message), "second");
    }

    #[test]
    fn long_message_is_cut_at_a_char_boundary() {
        let mut message = ErrorMessage::new();
        // "é" is two bytes, so the limit falls inside a char.
        let long = format!("a{}", "é".repeat(MAX_ERROR_MESSAGE_LEN));
        message.set(&long);
        let kept = text(&message);
        assert!(kept.len() <= MAX_ERROR_MESSAGE_LEN);
        assert_eq!(kept.len(), MAX_ERROR_MESSAGE_LEN - 1);
        assert!(long.starts_with(kept));
    }

    #[test]
    fn inner_nul_bytes_are_replaced() {
        let mut message = ErrorMessage::new();
        message.set("a\0b");
        assert_eq!(text(&message), "a b");
    }

    #[test]
    fn describe_panic_adds_location() {
        let location = std::panic::Location::caller();
        let described = describe_panic(Some("boom"), Some(location));
        assert_eq!(
            described,
            format!(
                "boom ({}:{}:{})",
                location.file(),
                location.line(),
                location.column()
            )
        );
    }

    #[test]
    fn describe_panic_without_payload_text() {
        assert_eq!(describe_panic(None, None), "Box<dyn Any>");
    }
}
