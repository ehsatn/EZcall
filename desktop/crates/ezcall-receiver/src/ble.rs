//! BLE GATT adapter behind the default `ble` feature (`btleplug`).
//!
//! OS permissions, pairing dialogs and UI remain in the host application.
//! The adapter scans for the EZcall service UUID, connects to a Sender
//! peripheral, discovers the control characteristics, enables TX
//! notifications/indications and writes RX chunks with response.

pub const SERVICE_UUID: &str = "1c79ea10-64d7-4f93-94ee-881acb0d5e74";
pub const RX_UUID: &str = "1c79ea11-64d7-4f93-94ee-881acb0d5e74";
pub const TX_UUID: &str = "1c79ea12-64d7-4f93-94ee-881acb0d5e74";
pub const AUDIO_RX_UUID: &str = "1c79ea13-64d7-4f93-94ee-881acb0d5e74";
pub const AUDIO_TX_UUID: &str = "1c79ea14-64d7-4f93-94ee-881acb0d5e74";
pub const RECEIVER_KEYS_UUID: &str = "1c79ea15-64d7-4f93-94ee-881acb0d5e74";

#[cfg(feature = "ble")]
mod adapter {
    use super::*;
    use crate::transport::{att_payload_limit, ReceiverTransport, TransportError};
    use async_trait::async_trait;
    use btleplug::api::{
        Central, CharPropFlags, Characteristic, Manager as _, Peripheral as _, ScanFilter,
        ValueNotification, WriteType,
    };
    use btleplug::platform::{Adapter, Manager, Peripheral};
    use futures::StreamExt;
    use std::pin::Pin;
    use std::time::Duration;
    use thiserror::Error;
    use uuid::Uuid;

    fn parse_uuid(value: &str) -> Uuid {
        Uuid::parse_str(value).unwrap_or_else(|_| Uuid::nil())
    }

    #[derive(Debug, Error)]
    pub enum BleError {
        #[error("bluetooth error: {0}")]
        Btle(#[from] btleplug::Error),
        #[error("no Bluetooth adapter is available")]
        NoAdapter,
        #[error("no EZcall Sender matched the selection")]
        DeviceNotFound,
        #[error("Sender GATT service is missing a required characteristic: {0}")]
        MissingCharacteristic(&'static str),
        #[error("Sender TX characteristic does not support notify or indicate")]
        TxUnsupported,
        #[error("notification stream ended")]
        NotificationEnded,
    }

    #[derive(Debug, Clone)]
    pub struct BleOptions {
        /// Match a peripheral by platform id or address string.
        pub device_id: Option<String>,
        /// Match a peripheral by advertised/local device name.
        pub device_name: Option<String>,
        pub scan_timeout: Duration,
        pub connect_timeout: Duration,
    }

    impl Default for BleOptions {
        fn default() -> Self {
            Self {
                device_id: None,
                device_name: None,
                scan_timeout: Duration::from_secs(12),
                connect_timeout: Duration::from_secs(15),
            }
        }
    }

    #[derive(Debug, Clone, PartialEq, Eq)]
    pub struct SenderDevice {
        pub id: String,
        pub address: String,
        pub name: Option<String>,
    }

    pub struct BleTransport {
        peripheral: Peripheral,
        rx: Characteristic,
        tx_uuid: Uuid,
        notifications: Pin<Box<dyn futures::Stream<Item = ValueNotification> + Send>>,
        receiver_keys_present: bool,
    }

    pub async fn default_adapter() -> Result<Adapter, BleError> {
        let manager = Manager::new().await?;
        let adapters = manager.adapters().await?;
        adapters.into_iter().next().ok_or(BleError::NoAdapter)
    }

    async fn describe_sender(peripheral: &Peripheral, service: Uuid) -> Option<SenderDevice> {
        let properties = peripheral.properties().await.ok().flatten()?;
        // `peripherals()` includes cached devices known to the adapter; require
        // the EZcall service UUID so non-EZcall devices are not listed.
        if !properties.services.contains(&service) {
            return None;
        }
        let name = properties
            .local_name
            .clone()
            .or_else(|| properties.advertisement_name.clone());
        Some(SenderDevice {
            id: format!("{:?}", peripheral.id()),
            address: peripheral.address().to_string(),
            name,
        })
    }

    pub async fn scan_senders(
        adapter: &Adapter,
        timeout: Duration,
    ) -> Result<Vec<SenderDevice>, BleError> {
        let service = parse_uuid(SERVICE_UUID);
        adapter
            .start_scan(ScanFilter {
                services: vec![service],
            })
            .await?;
        tokio::time::sleep(timeout).await;
        let _ = adapter.stop_scan().await;
        let peripherals = adapter.peripherals().await?;
        let mut out = Vec::new();
        for peripheral in peripherals {
            if let Some(device) = describe_sender(&peripheral, service).await {
                out.push(device);
            }
        }
        Ok(out)
    }

    fn matches_device(device: &SenderDevice, options: &BleOptions) -> bool {
        if let Some(wanted) = options.device_id.as_deref() {
            let wanted = wanted.trim();
            if !wanted.is_empty()
                && !device.id.eq_ignore_ascii_case(wanted)
                && !device.address.eq_ignore_ascii_case(wanted)
            {
                return false;
            }
        }
        if let Some(wanted) = options.device_name.as_deref() {
            let wanted = wanted.trim();
            if !wanted.is_empty()
                && device
                    .name
                    .as_deref()
                    .is_none_or(|name| !name.eq_ignore_ascii_case(wanted))
            {
                return false;
            }
        }
        true
    }

    /// Scan and connect to the selected (or first) Sender peripheral.
    pub async fn connect_sender(
        adapter: &Adapter,
        options: &BleOptions,
    ) -> Result<BleTransport, BleError> {
        let service = parse_uuid(SERVICE_UUID);
        adapter
            .start_scan(ScanFilter {
                services: vec![service],
            })
            .await?;
        tokio::time::sleep(options.scan_timeout).await;
        let _ = adapter.stop_scan().await;
        let peripherals = adapter.peripherals().await?;
        let mut selected: Option<Peripheral> = None;
        for peripheral in peripherals {
            let Some(device) = describe_sender(&peripheral, service).await else {
                continue;
            };
            if matches_device(&device, options) {
                selected = Some(peripheral);
                break;
            }
        }
        let peripheral = selected.ok_or(BleError::DeviceNotFound)?;
        connect_peripheral(peripheral, options.connect_timeout).await
    }

    pub async fn connect_peripheral(
        peripheral: Peripheral,
        connect_timeout: Duration,
    ) -> Result<BleTransport, BleError> {
        peripheral.connect_with_timeout(connect_timeout).await?;
        if let Err(error) = peripheral
            .discover_services_with_timeout(connect_timeout)
            .await
        {
            let _ = peripheral.disconnect().await;
            return Err(error.into());
        }
        let service = parse_uuid(SERVICE_UUID);
        let rx_uuid = parse_uuid(RX_UUID);
        let tx_uuid = parse_uuid(TX_UUID);
        let receiver_keys_uuid = parse_uuid(RECEIVER_KEYS_UUID);
        let mut rx: Option<Characteristic> = None;
        let mut tx: Option<Characteristic> = None;
        let mut receiver_keys_present = false;
        for characteristic in peripheral.characteristics() {
            if characteristic.service_uuid != service {
                continue;
            }
            if characteristic.uuid == rx_uuid {
                rx = Some(characteristic);
            } else if characteristic.uuid == tx_uuid {
                tx = Some(characteristic);
            } else if characteristic.uuid == receiver_keys_uuid {
                receiver_keys_present = true;
            }
        }
        let Some(rx) = rx else {
            let _ = peripheral.disconnect().await;
            return Err(BleError::MissingCharacteristic(RX_UUID));
        };
        let Some(tx) = tx else {
            let _ = peripheral.disconnect().await;
            return Err(BleError::MissingCharacteristic(TX_UUID));
        };
        if !tx
            .properties
            .intersects(CharPropFlags::NOTIFY | CharPropFlags::INDICATE)
        {
            let _ = peripheral.disconnect().await;
            return Err(BleError::TxUnsupported);
        }
        let notifications = match peripheral.notifications().await {
            Ok(notifications) => notifications,
            Err(error) => {
                let _ = peripheral.disconnect().await;
                return Err(error.into());
            }
        };
        if let Err(error) = peripheral.subscribe(&tx).await {
            let _ = peripheral.disconnect().await;
            return Err(error.into());
        }
        Ok(BleTransport {
            peripheral,
            rx,
            tx_uuid,
            notifications,
            receiver_keys_present,
        })
    }

    impl BleTransport {
        pub fn receiver_keys_present(&self) -> bool {
            self.receiver_keys_present
        }

        pub fn current_mtu(&self) -> u16 {
            self.peripheral.mtu()
        }
    }

    #[async_trait]
    impl ReceiverTransport for BleTransport {
        async fn read_chunk(&mut self) -> Result<Option<Vec<u8>>, TransportError> {
            loop {
                match self.notifications.next().await {
                    Some(notification) => {
                        if notification.uuid == self.tx_uuid {
                            return Ok(Some(notification.value));
                        }
                    }
                    None => return Ok(None),
                }
            }
        }

        async fn write_chunk(&mut self, chunk: &[u8]) -> Result<(), TransportError> {
            if chunk.is_empty() {
                return Err(TransportError::Frame("empty ATT write".to_owned()));
            }
            let max = self.max_write_len();
            if chunk.len() > max {
                return Err(TransportError::ChunkTooLarge {
                    size: chunk.len(),
                    max,
                });
            }
            self.peripheral
                .write(&self.rx, chunk, WriteType::WithResponse)
                .await
                .map_err(|error| TransportError::Io(error.to_string()))
        }

        fn max_write_len(&self) -> usize {
            att_payload_limit(self.peripheral.mtu())
        }

        fn receiver_keys_present(&self) -> bool {
            self.receiver_keys_present
        }

        async fn disconnect(&mut self) -> Result<(), TransportError> {
            if let Some(tx) = self
                .peripheral
                .characteristics()
                .into_iter()
                .find(|characteristic| characteristic.uuid == self.tx_uuid)
            {
                let _ = self.peripheral.unsubscribe(&tx).await;
            }
            self.peripheral
                .disconnect()
                .await
                .map_err(|error| TransportError::Io(error.to_string()))
        }
    }
}

#[cfg(feature = "ble")]
pub use adapter::{
    connect_peripheral, connect_sender, default_adapter, scan_senders, BleError, BleOptions,
    BleTransport, SenderDevice,
};
