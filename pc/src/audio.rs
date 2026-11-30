//! Plays the phone's audio into VB-CABLE, which apps see as a microphone.

use std::collections::VecDeque;
use std::sync::{mpsc, Arc, Mutex};

use cpal::traits::{DeviceTrait, HostTrait, StreamTrait};
use cpal::{FromSample, SampleFormat, SizedSample};

const CABLE_NAME: &str = "CABLE Input";
const CABLE_DRIVER: &str = "(VB-Audio Virtual Cable)"; // stays the same if the device is renamed

/// Absorbs Wi-Fi timing wobble while keeping delay bounded (16-bit mono).
pub struct JitterBuffer {
    data: VecDeque<i16>,
    per_ms: usize,
    target: usize,
    limit: usize,
    primed: bool,
}

impl JitterBuffer {
    pub fn new(rate: u32) -> Self {
        let per_ms = rate as usize / 1000;
        Self { data: VecDeque::new(), per_ms, target: per_ms * 60, limit: per_ms * 240, primed: false }
    }

    pub fn push(&mut self, samples: impl Iterator<Item = i16>) {
        self.data.extend(samples);
        if self.data.len() > self.limit {
            // Fell behind: skip to the newest audio.
            let extra = self.data.len() - self.target;
            self.data.drain(..extra);
        }
    }

    /// The next sample, or None while silent (still filling, or ran dry).
    pub fn pop(&mut self) -> Option<i16> {
        if !self.primed {
            if self.data.len() < self.target {
                return None;
            }
            self.primed = true;
        }
        let next = self.data.pop_front();
        self.primed = next.is_some();
        next
    }

    pub fn clear(&mut self) {
        self.data.clear();
        self.primed = false;
    }

    pub fn ms(&self) -> usize {
        self.data.len() / self.per_ms.max(1)
    }
}

pub type SharedBuffer = Arc<Mutex<JitterBuffer>>;

/// Converts from the phone's sample rate to the device's by drawing straight lines between samples.
struct Resampler {
    step: f64,
    position: f64,
    from: f32,
    to: f32,
}

impl Resampler {
    fn new(source: u32, device: u32) -> Self {
        Self { step: source as f64 / device as f64, position: 1.0, from: 0.0, to: 0.0 }
    }

    fn next(&mut self, mut pull: impl FnMut() -> f32) -> f32 {
        while self.position >= 1.0 {
            self.from = self.to;
            self.to = pull();
            self.position -= 1.0;
        }
        let value = self.from + (self.to - self.from) * self.position as f32;
        self.position += self.step;
        value
    }
}

enum Command {
    Start(SharedBuffer, u32, mpsc::Sender<Result<(), String>>),
    Stop,
}

/// Owns the audio stream on its own thread, because Windows streams can't move between threads.
#[derive(Clone)]
pub struct Output {
    commands: Option<mpsc::Sender<Command>>,
    pub label: String,
}

impl Output {
    /// Test mode: accepts audio and discards it.
    pub fn silent() -> Self {
        Self { commands: None, label: "no audio (test mode)".to_string() }
    }

    pub fn cable() -> Result<Self, String> {
        let label = find_cable()?.name().map_err(|e| e.to_string())?;
        let (commands, inbox) = mpsc::channel::<Command>();
        std::thread::spawn(move || {
            let mut _stream: Option<cpal::Stream> = None; // dropping it stops playback
            for command in inbox {
                _stream = None;
                if let Command::Start(buffer, rate, reply) = command {
                    match play(buffer, rate) {
                        Ok(stream) => {
                            _stream = Some(stream);
                            let _ = reply.send(Ok(()));
                        }
                        Err(error) => {
                            let _ = reply.send(Err(error));
                        }
                    }
                }
            }
        });
        Ok(Self { commands: Some(commands), label })
    }

    pub fn start(&self, buffer: SharedBuffer, rate: u32) -> Result<(), String> {
        let Some(commands) = &self.commands else { return Ok(()) };
        let (reply, answer) = mpsc::channel();
        commands.send(Command::Start(buffer, rate, reply)).map_err(|e| e.to_string())?;
        answer.recv_timeout(std::time::Duration::from_secs(5)).map_err(|e| e.to_string())?
    }

    pub fn stop(&self) {
        if let Some(commands) = &self.commands {
            let _ = commands.send(Command::Stop);
        }
    }
}

/// "CABLE Input", or any other output of the cable driver if it was renamed (but not the 16-channel one).
fn pick_cable<'a>(names: &[&'a str]) -> Option<&'a str> {
    names.iter().copied().find(|n| n.contains(CABLE_NAME)).or_else(|| {
        names
            .iter()
            .copied()
            .find(|n| n.contains(CABLE_DRIVER) && !n.replace(' ', "").to_lowercase().contains("16ch"))
    })
}

fn find_cable() -> Result<cpal::Device, String> {
    // Not output_devices(): it probes every format of every device, which takes seconds.
    // Instead, ask only the cable's devices whether they are outputs.
    let devices: Vec<(String, cpal::Device)> = cpal::default_host()
        .devices()
        .map_err(|e| format!("Could not list audio devices: {e}"))?
        .filter_map(|d| d.name().ok().map(|name| (name, d)))
        .filter(|(name, d)| {
            (name.contains(CABLE_NAME) || name.contains(CABLE_DRIVER)) && d.default_output_config().is_ok()
        })
        .collect();
    let names: Vec<&str> = devices.iter().map(|(name, _)| name.as_str()).collect();
    let wanted = pick_cable(&names).map(str::to_string).ok_or_else(|| {
        "The virtual cable was not found.\nInstall VB-CABLE from vb-audio.com/Cable, restart Windows, then open PhoneMic again."
            .to_string()
    })?;
    devices
        .into_iter()
        .find(|(name, _)| *name == wanted)
        .map(|(_, device)| device)
        .ok_or_else(|| "The virtual cable disappeared.".to_string())
}

fn play(buffer: SharedBuffer, rate: u32) -> Result<cpal::Stream, String> {
    let device = find_cable()?;
    let supported = device.default_output_config().map_err(|e| e.to_string())?;
    let config = supported.config();
    let stream = match supported.sample_format() {
        SampleFormat::F32 => build::<f32>(&device, &config, buffer, rate),
        SampleFormat::I16 => build::<i16>(&device, &config, buffer, rate),
        SampleFormat::I32 => build::<i32>(&device, &config, buffer, rate),
        other => return Err(format!("Unsupported cable format: {other}")),
    }?;
    stream.play().map_err(|e| e.to_string())?;
    Ok(stream)
}

fn build<T: SizedSample + FromSample<f32>>(
    device: &cpal::Device,
    config: &cpal::StreamConfig,
    buffer: SharedBuffer,
    rate: u32,
) -> Result<cpal::Stream, String> {
    let channels = config.channels as usize;
    let mut resampler = Resampler::new(rate, config.sample_rate.0);
    device
        .build_output_stream(
            config,
            move |output: &mut [T], _| {
                let mut buffer = buffer.lock().unwrap_or_else(|e| e.into_inner());
                for frame in output.chunks_mut(channels) {
                    let value = resampler.next(|| buffer.pop().map_or(0.0, |s| s as f32 / 32768.0));
                    // The voice goes to the front pair; any further channels stay silent.
                    for (channel, sample) in frame.iter_mut().enumerate() {
                        *sample = T::from_sample(if channel < 2 { value } else { 0.0 });
                    }
                }
            },
            |error| eprintln!("Audio error: {error}"),
            None,
        )
        .map_err(|e| e.to_string())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn ones(ms: usize) -> impl Iterator<Item = i16> {
        std::iter::repeat(1).take(48 * ms)
    }

    #[test]
    fn buffer_waits_then_plays_and_refills_after_running_dry() {
        let mut b = JitterBuffer::new(48_000);
        b.push(ones(40));
        assert_eq!(b.pop(), None, "silent until 60 ms is buffered");
        b.push(ones(20));
        assert_eq!(b.pop(), Some(1));
        while b.pop().is_some() {}
        b.push(ones(20));
        assert_eq!(b.pop(), None, "refills before playing again");
    }

    #[test]
    fn buffer_caps_delay_after_a_burst() {
        let mut b = JitterBuffer::new(48_000);
        b.push(ones(500));
        assert_eq!(b.ms(), 60);
        b.clear();
        assert_eq!(b.ms(), 0);
    }

    #[test]
    fn resampler_keeps_the_same_rate_untouched_and_converts_others() {
        let mut same = Resampler::new(48_000, 48_000);
        let mut n = 0.0;
        let out: Vec<f32> = (0..5).map(|_| same.next(|| { n += 1.0; n })).collect();
        assert_eq!(out, vec![0.0, 1.0, 2.0, 3.0, 4.0]);

        let mut down = Resampler::new(44_100, 48_000);
        let mut pulled = 0u32;
        for _ in 0..48_000 {
            down.next(|| { pulled += 1; 0.0 });
        }
        assert!((44_099..=44_102).contains(&pulled), "{pulled}");
    }

    #[test]
    fn finds_the_cable_even_when_renamed() {
        let renamed = ["Speakers", "CABLE In 16ch (VB-Audio Virtual Cable)", "PhoneMic (VB-Audio Virtual Cable)"];
        assert_eq!(pick_cable(&renamed), Some("PhoneMic (VB-Audio Virtual Cable)"));
        let normal = ["CABLE In 16ch (VB-Audio Virtual Cable)", "CABLE Input (VB-Audio Virtual Cable)"];
        assert_eq!(pick_cable(&normal), Some("CABLE Input (VB-Audio Virtual Cable)"));
        assert_eq!(pick_cable(&["Speakers"]), None);
    }
}
