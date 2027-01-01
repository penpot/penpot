use thiserror::Error;

pub const RECOVERABLE_ERROR: u8 = 0x01;
pub const CRITICAL_ERROR: u8 = 0x02;

// This is not really dead code, #[wasm_error] macro replaces this by something else.
#[allow(dead_code)]
pub type Result<T> = std::result::Result<T, Error>;

#[derive(Error, Debug)]
pub enum Error {
    #[error("[Recoverable] {0}")]
    RecoverableError(String),
    #[error("[Critical] {0}")]
    CriticalError(String),
}

impl Error {
    /// A failed frame is recoverable whatever stopped it; the message keeps the cause.
    pub fn into_rendering_error(self) -> Self {
        Error::RecoverableError(format!("Error rendering: {self}"))
    }
}

impl From<Error> for u8 {
    fn from(error: Error) -> Self {
        match error {
            Error::RecoverableError(_) => RECOVERABLE_ERROR,
            Error::CriticalError(_) => CRITICAL_ERROR,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn rendering_error_is_recoverable_and_keeps_the_cause() {
        let error = Error::CriticalError("Surface not found".to_string()).into_rendering_error();

        assert_eq!(
            error.to_string(),
            "[Recoverable] Error rendering: [Critical] Surface not found"
        );
        assert_eq!(u8::from(error), RECOVERABLE_ERROR);
    }
}
