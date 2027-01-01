use crate::{BleResult, scan::Single, stop::{Gate, StopPlan}};
use async_trait::async_trait;
#[cfg(target_os = "android")]
use btleplug::{
    api::{BDAddr, Central, CentralEvent, CharPropFlags, Manager as _, Peripheral as _, ScanFilter},
    platform::{Adapter, Manager, Peripheral},
};
use buttplug_client::{ButtplugClient, ButtplugClientEvent};
use buttplug_client_in_process::ButtplugInProcessClientConnectorBuilder;
use buttplug_core::errors::ButtplugDeviceError;
use buttplug_server::{ButtplugServerBuilder, device::{ServerDeviceManager, ServerDeviceManagerBuilder, hardware::{
    GenericHardwareSpecializer, Hardware, HardwareConnector, HardwareSpecializer,
    communication::HardwareCommunicationManagerEvent as Event,
}}};
use buttplug_server_device_config::{BluetoothLESpecifier, DeviceConfigurationManager, Endpoint,
    ProtocolCommunicationSpecifier as Spec, load_protocol_configs};
#[cfg(target_os = "android")]
use buttplug_server_hwmgr_btleplug::btleplug_hardware::BtlePlugHardware;
use futures::StreamExt;
use std::{collections::HashMap, time::Duration, sync::Arc};
use tokio::time::timeout;

const SCAN: &str = "蓝牙扫描失败，请检查蓝牙和附近设备权限";
const GATT: &str = "无法连接所选设备，请确认设备可用且未被占用";
const CONFIG: &str = "蓝牙设备数据库加载失败";
const PROTOCOL: &str = "仅支持可安全停止的 Lovense 型号";

fn matches_lovense(name: &str, data: Option<&Vec<u8>>, service_match: bool) -> bool {
    !name.contains('*') && (name.starts_with("LVS-") || name.starts_with("LOVE-")
        || data.is_some_and(|d| d.starts_with(&[0xff, 0x21])) || service_match)
}
const SERVER: &str = "进程内设备服务连接失败";

// Kotlin's system scan does not populate droidplug. Subscribe before scanning,
// never consult an unfiltered cached device, and stop scanning before GATT.
#[cfg(target_os = "android")]
async fn find(adapter: &Adapter, target: BDAddr) -> BleResult<Peripheral> {
    let mut events = adapter.events().await.map_err(|_| SCAN)?;
    adapter.clear_peripherals().await.map_err(|_| SCAN)?;
    adapter.start_scan(ScanFilter::default()).await.map_err(|_| SCAN)?;
    while let Some(event) = events.next().await {
        let id = match event {
            CentralEvent::DeviceDiscovered(id) | CentralEvent::DeviceUpdated(id) => id,
            _ => continue,
        };
        if id.to_string() != target.to_string() { continue; }
        let Ok(p) = adapter.peripheral(&id).await else { continue };
        if p.address() != target { continue; }
        if let Some(props) = p.properties().await.map_err(|_| SCAN)?
            && props.address == target && (props.local_name.is_some() || !props.services.is_empty()
                || props.manufacturer_data.contains_key(&620)) {
            return Ok(p);
        }
    }
    Err(SCAN)
}

// A single-use communication manager: no background adapter task or automatic
// connection to neighbouring devices. Only the already selected link exists.
struct Selected {
    spec: Spec,
    hardware: Option<Hardware>,
}
impl std::fmt::Debug for Selected {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result { f.write_str("Selected") }
}
#[async_trait]
impl HardwareConnector for Selected {
    fn specifier(&self) -> Spec { self.spec.clone() }
    async fn connect(&mut self) -> Result<Box<dyn HardwareSpecializer>, ButtplugDeviceError> {
        let hw = self.hardware.take().ok_or_else(|| ButtplugDeviceError::DeviceConnectionError(GATT.into()))?;
        Ok(Box::new(GenericHardwareSpecializer::new(hw)))
    }
}

#[derive(Default)]
pub struct Link {
    #[cfg(target_os = "android")]
    adapter: Option<Adapter>,
    #[cfg(target_os = "android")]
    scanning: bool,
    #[cfg(target_os = "android")]
    peripheral: Option<Peripheral>,
    client: Option<ButtplugClient>,
    plan: Option<StopPlan>,
    // The same devices the local Intiface entry (intiface.rs) hands to the bridge.
    shared: Option<Arc<ServerDeviceManager>>,
}

impl Link {
    #[cfg(target_os = "android")]
    pub async fn open(&mut self, address: BDAddr) -> BleResult<String> {
        let adapter = Manager::new().await.map_err(|_| SCAN)?.adapters().await.map_err(|_| SCAN)?
            .into_iter().next().ok_or(SCAN)?;
        self.adapter = Some(adapter.clone());
        self.scanning = true;
        let found = timeout(Duration::from_secs(10), find(&adapter, address)).await;
        adapter.stop_scan().await.map_err(|_| SCAN)?;
        self.scanning = false;
        let p = found.map_err(|_| "未再次发现所选地址，请靠近设备后重试")??;
        let props = p.properties().await.map_err(|_| SCAN)?.ok_or(SCAN)?;
        let name = props.local_name.unwrap_or_default();
        let spec = Spec::BluetoothLE(BluetoothLESpecifier::new_from_device(
            &name, &props.manufacturer_data, &props.services,
        ));
        // None explicitly selects the v5 database compiled into device_config.
        // DeviceConfigurationManagerBuilder::default() alone would be empty.
        let dcm = tokio::task::spawn_blocking(|| load_protocol_configs(&None, &None, false)?.finish())
            .await.map_err(|_| CONFIG)?.map_err(|_| CONFIG)?;
        let btle = {
            let mut matches = dcm.base_communication_specifiers().iter()
                .filter(|(_, specs)| specs.contains(&spec));
            let (key, specs) = matches.next().ok_or(PROTOCOL)?;
            if matches.next().is_some() || key != "lovense" { return Err(PROTOCOL); }
            specs.iter().find_map(|s| match s {
                Spec::BluetoothLE(ble) if *s == spec => Some(ble.clone()),
                _ => None,
            }).ok_or(PROTOCOL)?
        };
        // Match the Kotlin scan policy too: upstream manufacturer matching
        // alone also accepts truncated or embedded byte subsequences.
        if !matches_lovense(&name, props.manufacturer_data.get(&620),
            props.services.iter().any(|id| btle.advertised_services().contains(id))) {
            return Err(PROTOCOL);
        }
        if p.address() != address || props.address != address { return Err(GATT); }
        self.peripheral = Some(p.clone());
        p.connect().await.map_err(|_| GATT)?;
        p.discover_services().await.map_err(|_| GATT)?;
        let mut endpoints = HashMap::new();
        let mut uuids = HashMap::new();
        let chars = p.characteristics();
        for (service, mapping) in btle.services() {
            for (endpoint, uuid) in mapping {
                let Some(c) = chars.iter().find(|c| c.service_uuid == *service && c.uuid == *uuid) else { continue };
                // droidplug resolves characteristics by UUID, not service + UUID.
                if chars.iter().filter(|ch| ch.uuid == *uuid).count() != 1 { return Err(PROTOCOL); }
                if endpoints.insert(*endpoint, c.clone()).is_some() { return Err(PROTOCOL); }
                uuids.insert(*uuid, *endpoint);
            }
        }
        let tx = endpoints.get(&Endpoint::Tx).ok_or(PROTOCOL)?;
        let rx = endpoints.get(&Endpoint::Rx).ok_or(PROTOCOL)?;
        if tx.service_uuid != rx.service_uuid
            || !tx.properties.intersects(CharPropFlags::WRITE | CharPropFlags::WRITE_WITHOUT_RESPONSE)
            || !rx.properties.intersects(CharPropFlags::NOTIFY | CharPropFlags::INDICATE) {
            return Err(PROTOCOL);
        }
        let keys: Vec<_> = endpoints.keys().copied().collect();
        let transport = BtlePlugHardware::new(p.clone(), &name,
            adapter.events().await.map_err(|_| GATT)?, p.notifications().await.map_err(|_| GATT)?,
            endpoints, uuids);
        let gate = Gate::new(Arc::new(transport));
        let hw = Hardware::new(&name, &address.to_string(), &keys, &None, false, Box::new(gate.clone()));
        let model = self.bind(dcm, spec, hw, gate).await?;
        if !p.is_connected().await.unwrap_or(false) { return Err(GATT); }
        Ok(model)
    }

    async fn bind(&mut self, dcm: DeviceConfigurationManager, spec: Spec, hw: Hardware, gate: Gate) -> BleResult<String> {
        let only = Single::found(Event::DeviceFound {
            name: hw.name().clone(), address: hw.address().clone(),
            creator: Box::new(Selected { spec, hardware: Some(hw) }),
        });
        let manager = ServerDeviceManagerBuilder::new(dcm).comm_manager(only).finish().map_err(|_| SERVER)?;
        let server = ButtplugServerBuilder::new(manager).finish().map_err(|_| SERVER)?;
        self.shared = Some(server.device_manager());
        let connector = ButtplugInProcessClientConnectorBuilder::default().server(server).finish();
        let client = self.client.insert(ButtplugClient::new("Otter BLE"));
        client.connect(connector).await.map_err(|_| SERVER)?;
        let mut events = Box::pin(client.event_stream());
        client.start_scanning().await.map_err(|_| SERVER)?;
        while let Some(event) = events.next().await {
            match event {
                ButtplugClientEvent::DeviceAdded(device) => {
                    // The shared protocol also covers other brands and has a
                    // generic single-motor fallback. Neither proves a full stop.
                    if !device.name().starts_with("Lovense ") || device.name() == "Lovense Device" {
                        return Err(PROTOCOL);
                    }
                    self.plan = Some(gate.encode(&device, self.shared.clone().ok_or(SERVER)?).await?);
                    return Ok(device.name().clone());
                }
                ButtplugClientEvent::Error(_) | ButtplugClientEvent::ServerDisconnect
                    | ButtplugClientEvent::DeviceRemoved(_) => return Err(GATT),
                _ => {}
            }
        }
        Err(SERVER)
    }

    /// Devices to hand to the local Intiface entry. None until a device is really connected:
    /// a failed open must not expose a half-initialised manager.
    pub fn shared(&self) -> Option<crate::intiface::Bridge> {
        Some(crate::intiface::Bridge { manager: self.shared.clone()?, plan: self.plan.clone()? })
    }

    #[cfg(target_os = "android")]
    pub async fn live(&self) -> bool {
        if let Some(p) = &self.peripheral { p.is_connected().await.unwrap_or(false) } else { false }
    }

    pub async fn stop(&self) -> BleResult<()> {
        let plan = self.plan.as_ref().ok_or("设备尚未就绪，未写入停止指令")?;
        timeout(Duration::from_secs(3), plan.write()).await
            .map_err(|_| "停止写入超时，请手动关闭设备")?
    }

    pub async fn close(&mut self) -> bool {
        #[allow(unused_mut)]
        let mut ok = true;
        #[cfg(target_os = "android")]
        if let Some(adapter) = self.adapter.take() && self.scanning {
            ok &= adapter.stop_scan().await.is_ok();
        }
        #[cfg(target_os = "android")]
        if let Some(p) = self.peripheral.take() {
            ok &= matches!(timeout(Duration::from_secs(2), p.disconnect()).await, Ok(Ok(())));
        }
        if let Some(client) = self.client.take() {
            let _ = timeout(Duration::from_millis(500), client.disconnect()).await;
        }
        self.plan = None;
        self.shared = None;
        ok
    }
}

#[cfg(test)]
#[path = "tests.rs"]
mod tests;
