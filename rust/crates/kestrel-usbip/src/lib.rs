use bytes::{Buf, BufMut, Bytes, BytesMut};
use kestrel_proto::UsbDeviceDescriptor;
use serde::{Deserialize, Serialize};
use thiserror::Error;

pub const USBIP_VERSION: u16 = 0x0111;
pub const OP_REQ_DEVLIST: u16 = 0x8005;
pub const OP_REP_DEVLIST: u16 = 0x0005;
pub const OP_REQ_IMPORT: u16 = 0x8003;
pub const OP_REP_IMPORT: u16 = 0x0003;
pub const USBIP_CMD_SUBMIT: u32 = 0x0000_0001;
pub const USBIP_RET_SUBMIT: u32 = 0x0000_0003;

#[derive(Debug, Error)]
pub enum UsbBridgeError {
    #[error("packet too short: need {need} bytes, got {got}")]
    Truncated { need: usize, got: usize },
    #[error("unsupported USB/IP version: 0x{0:04x}")]
    UnsupportedVersion(u16),
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum SerialDriverKind {
    CdcAcm,
    Cp210x,
    Ch340,
    Ftdi,
    StLinkDebug,
    GenericUsbIpOnly,
}

/// Identifies well-known embedded & maker USB devices for zero-kernel-module serial PTY bridging.
pub fn classify_usb_device(vendor_id: u16, product_id: u16, usb_class: u8) -> SerialDriverKind {
    match (vendor_id, product_id) {
        (0x10C4, 0xEA60..=0xEA71) => SerialDriverKind::Cp210x,
        (0x1A86, 0x7523 | 0x5523 | 0x55D4) => SerialDriverKind::Ch340,
        (0x0403, 0x6001 | 0x6010 | 0x6014 | 0x6015) => SerialDriverKind::Ftdi,
        (0x0483, 0x3748 | 0x374B | 0x374E | 0x374F | 0x3752 | 0x3753) => {
            SerialDriverKind::StLinkDebug
        }
        _ if usb_class == 0x02 => SerialDriverKind::CdcAcm,
        _ => SerialDriverKind::GenericUsbIpOnly,
    }
}

/// Chooses the best transport mode: native USB/IP when guest kernel has `vhci_hcd`,
/// or userspace serial PTY proxy for supported adapters on non-vhci kernels.
pub fn select_transport_mode(
    vendor_id: u16,
    product_id: u16,
    usb_class: u8,
    guest_has_vhci_hcd: bool,
) -> (&'static str, SerialDriverKind) {
    let kind = classify_usb_device(vendor_id, product_id, usb_class);
    if guest_has_vhci_hcd {
        ("usbip", kind)
    } else if kind != SerialDriverKind::GenericUsbIpOnly {
        ("serial_pty", kind)
    } else {
        ("usbip", kind)
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct UsbIpHeaderBasic {
    pub command: u32,
    pub seqnum: u32,
    pub devid: u32,
    pub direction: u32, // 0 = OUT, 1 = IN
    pub ep: u32,
}

impl UsbIpHeaderBasic {
    pub const LEN: usize = 20;

    pub fn encode(&self) -> Bytes {
        let mut buf = BytesMut::with_capacity(Self::LEN);
        buf.put_u32(self.command);
        buf.put_u32(self.seqnum);
        buf.put_u32(self.devid);
        buf.put_u32(self.direction);
        buf.put_u32(self.ep);
        buf.freeze()
    }

    pub fn decode(mut data: &[u8]) -> Result<Self, UsbBridgeError> {
        if data.len() < Self::LEN {
            return Err(UsbBridgeError::Truncated {
                need: Self::LEN,
                got: data.len(),
            });
        }
        Ok(Self {
            command: data.get_u32(),
            seqnum: data.get_u32(),
            devid: data.get_u32(),
            direction: data.get_u32(),
            ep: data.get_u32(),
        })
    }
}

pub fn build_descriptor(
    bus_id: &str,
    vendor_id: u16,
    product_id: u16,
    usb_class: u8,
    manufacturer: &str,
    product_name: &str,
    guest_has_vhci_hcd: bool,
) -> UsbDeviceDescriptor {
    let (transport, _) =
        select_transport_mode(vendor_id, product_id, usb_class, guest_has_vhci_hcd);
    UsbDeviceDescriptor {
        bus_id: bus_id.to_string(),
        vendor_id: vendor_id as u32,
        product_id: product_id as u32,
        manufacturer: manufacturer.to_string(),
        product_name: product_name.to_string(),
        transport_mode: transport.to_string(),
        attached: false,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn recognizes_embedded_adapters_and_roundtrips_usbip_header() {
        assert_eq!(
            classify_usb_device(0x1A86, 0x7523, 0xFF),
            SerialDriverKind::Ch340
        );
        assert_eq!(
            classify_usb_device(0x0483, 0x374B, 0x00),
            SerialDriverKind::StLinkDebug
        );
        assert_eq!(
            select_transport_mode(0x10C4, 0xEA60, 0xFF, false),
            ("serial_pty", SerialDriverKind::Cp210x)
        );
        assert_eq!(
            select_transport_mode(0x10C4, 0xEA60, 0xFF, true),
            ("usbip", SerialDriverKind::Cp210x)
        );

        let hdr = UsbIpHeaderBasic {
            command: USBIP_CMD_SUBMIT,
            seqnum: 7,
            devid: 0x0001_0002,
            direction: 1,
            ep: 2,
        };
        let encoded = hdr.encode();
        assert_eq!(UsbIpHeaderBasic::decode(&encoded).unwrap(), hdr);
    }
}
