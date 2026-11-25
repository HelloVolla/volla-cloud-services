//! Update the coordinator zomes of an installed app in place.
//!
//! An app client sends its happ bundle every time it calls [`Runtime::setup_app`]. When the app is
//! already installed, the bundle's coordinator zomes are compared with those of each installed cell,
//! and the ones that differ are swapped in, so the app runs the code its client ships.
//!
//! The app is never reinstalled, and nothing changes unless the bundle's integrity zomes are
//! identical to the installed ones. Every DNA hash, source chain and network stays as it is.
//!
//! The comparison follows the coordinator update in Volla Messages' `happ_update.rs`, which is
//! ported from darksoil-studio's tauri-plugin-holochain.

use crate::{Runtime, RuntimeError, RuntimeResult};
use holochain::conductor::{api::CellInfo, error::ConductorError};
use holochain_types::prelude::{
    AppBundle, AppStatus, CellId, CoordinatorZomes, DnaBundle, DnaDef, DnaDefHashed, DnaError,
    DnaFile, DnaModifiersOpt, DnaWasm, HasHash, InstalledAppId, RoleName, ZomeName,
};
use log::{debug, warn};
use std::collections::{BTreeMap, BTreeSet, HashMap};
use std::hash::{DefaultHasher, Hash, Hasher};
use tokio::sync::Mutex;

/// What [`Runtime::update_app_coordinators`] did
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum CoordinatorUpdateOutcome {
    /// This bundle was already compared with the installed app since the runtime started
    AlreadyChecked,

    /// The installed coordinator zomes already match the bundle
    UpToDate,

    /// The coordinator zomes of these cells were replaced by those in the bundle
    Updated {
        cells: Vec<CellId>,
        /// Whether the app was disabled and enabled again to run the new code.
        /// Only an enabled app is restarted, a disabled app stays disabled.
        restarted: bool,
    },

    /// The bundle doesn't match the installed app, which was left untouched
    Incompatible { reason: String },
}

/// Serialises coordinator updates, and remembers the last bundle checked for each app
#[derive(Default)]
pub(crate) struct CoordinatorUpdates(Mutex<HashMap<InstalledAppId, u64>>);

/// The coordinator zomes to replace in one cell
struct CellUpdate {
    cell_id: CellId,
    zomes: CoordinatorZomes,
    wasms: Vec<DnaWasm>,
}

impl Runtime {
    /// Update the coordinator zomes of an installed app to those in a happ bundle
    ///
    /// Each provisioned and cloned cell is compared with the bundle, and only the coordinator zomes
    /// that differ are replaced. Nothing is changed unless, for every cell, the bundle's integrity
    /// zomes are identical and the bundle's DNA, given the cell's installed modifiers, hashes to the
    /// cell's DNA hash. The bundle's own network seed and properties are never applied.
    ///
    /// If anything was updated and the app is enabled, it is disabled and enabled again so its cells
    /// run the new code. A disabled app stays disabled, and runs the new code once it is enabled.
    ///
    /// A bundle is compared once per runtime start: calling again with the same bundle returns
    /// [`CoordinatorUpdateOutcome::AlreadyChecked`]. A call that fails is tried again in full.
    pub async fn update_app_coordinators(
        &self,
        installed_app_id: InstalledAppId,
        happ_bytes: &[u8],
    ) -> RuntimeResult<CoordinatorUpdateOutcome> {
        // Held for the whole update, as the conductor doesn't support concurrent coordinator updates
        let mut checked = self.coordinator_updates.0.lock().await;
        let fingerprint = fingerprint(happ_bytes);
        if checked.get(&installed_app_id) == Some(&fingerprint) {
            return Ok(CoordinatorUpdateOutcome::AlreadyChecked);
        }

        let outcome = self
            .compare_and_update_coordinators(&installed_app_id, happ_bytes)
            .await?;

        // Logged as warnings, the lowest level the Android logger passes on, so updates show in logcat
        match &outcome {
            CoordinatorUpdateOutcome::Updated { cells, restarted } => warn!(
                "Updated the coordinator zomes of app {installed_app_id} in {} cell(s), restarted: {restarted}",
                cells.len()
            ),
            CoordinatorUpdateOutcome::Incompatible { reason } => warn!(
                "Not updating the coordinator zomes of app {installed_app_id}: {reason}"
            ),
            _ => debug!("Coordinator zomes of app {installed_app_id}: {outcome:?}"),
        }

        checked.insert(installed_app_id, fingerprint);
        Ok(outcome)
    }

    async fn compare_and_update_coordinators(
        &self,
        installed_app_id: &InstalledAppId,
        happ_bytes: &[u8],
    ) -> RuntimeResult<CoordinatorUpdateOutcome> {
        let app = self
            .list_apps()
            .await?
            .into_iter()
            .find(|app| &app.installed_app_id == installed_app_id)
            .ok_or_else(|| RuntimeError::AppNotInstalled(installed_app_id.clone()))?;
        let bundle_dnas = bundle_dna_files(happ_bytes).await?;

        // Compare every cell before changing any, so a mismatch anywhere leaves the whole app untouched
        let installed_roles: BTreeSet<&RoleName> = app.cell_info.keys().collect();
        let bundle_roles: BTreeSet<&RoleName> = bundle_dnas.keys().collect();
        if installed_roles != bundle_roles {
            return Ok(CoordinatorUpdateOutcome::Incompatible {
                reason: format!(
                    "the bundle has roles {bundle_roles:?}, the app has roles {installed_roles:?}"
                ),
            });
        }

        let mut updates = Vec::new();
        let mut removed = BTreeSet::new();
        for (role_name, cells) in &app.cell_info {
            let Some(bundle_dna) = &bundle_dnas[role_name] else {
                return Ok(CoordinatorUpdateOutcome::Incompatible {
                    reason: format!("role {role_name} has no DNA in the bundle"),
                });
            };

            for cell in cells {
                let cell_id = match cell {
                    CellInfo::Provisioned(cell) => &cell.cell_id,
                    CellInfo::Cloned(cell) => &cell.cell_id,
                    CellInfo::Stem(_) => continue,
                };
                let installed = self
                    .conductor
                    .get_dna_def(cell_id)
                    .ok_or_else(|| ConductorError::CellMissing(cell_id.clone()))?;

                if let Some(reason) = integrity_mismatch(cell_id, &installed, bundle_dna.dna_def())
                {
                    return Ok(CoordinatorUpdateOutcome::Incompatible { reason });
                }

                removed.extend(removed_coordinators(&installed, bundle_dna.dna_def()));
                let update = changed_coordinators(cell_id, &installed, bundle_dna)?;
                if !update.zomes.is_empty() {
                    updates.push(update);
                }
            }
        }

        if !removed.is_empty() {
            warn!(
                "Coordinator zomes {removed:?} of app {installed_app_id} are not in its bundle, but cannot be removed and stay installed"
            );
        }
        if updates.is_empty() {
            return Ok(CoordinatorUpdateOutcome::UpToDate);
        }

        let mut cells = Vec::with_capacity(updates.len());
        for CellUpdate {
            cell_id,
            zomes,
            wasms,
        } in updates
        {
            self.conductor
                .update_coordinators(cell_id.clone(), zomes, wasms)
                .await?;
            cells.push(cell_id);
        }

        let restarted = app.status == AppStatus::Enabled;
        if restarted {
            self.restart_app(installed_app_id.clone()).await?;
        }

        Ok(CoordinatorUpdateOutcome::Updated { cells, restarted })
    }

    /// Disable and enable an app, so its cells start again with their current code
    async fn restart_app(&self, installed_app_id: InstalledAppId) -> RuntimeResult<()> {
        self.disable_app(installed_app_id.clone()).await?;
        if let Err(e) = self.enable_app(installed_app_id.clone()).await {
            // The app was enabled before, so don't leave it disabled after one failed attempt
            warn!("Failed to enable app {installed_app_id} after updating its coordinator zomes, retrying: {e}");
            self.enable_app(installed_app_id).await?;
        }
        Ok(())
    }
}

/// The DNA of each role in a happ bundle, or `None` for a role whose DNA isn't in the bundle
async fn bundle_dna_files(happ_bytes: &[u8]) -> RuntimeResult<BTreeMap<RoleName, Option<DnaFile>>> {
    let bundle = AppBundle::unpack(happ_bytes)?.into_inner();

    let mut dna_files = BTreeMap::new();
    for role in bundle.manifest().app_roles() {
        let dna_file = match &role.dna.path {
            Some(path) => {
                let bytes = bundle.get_resource(path).ok_or_else(|| {
                    RuntimeError::InvalidArguments(format!(
                        "DNA {path} of role {} is missing from the bundle",
                        role.name
                    ))
                })?;
                let (dna_file, _) = DnaBundle::unpack(bytes.as_ref())?
                    .into_dna_file(DnaModifiersOpt::none())
                    .await?;
                Some(dna_file)
            }
            None => None,
        };
        dna_files.insert(role.name, dna_file);
    }

    Ok(dna_files)
}

/// Why a bundle's DNA must not update an installed cell, if it must not
fn integrity_mismatch(cell_id: &CellId, installed: &DnaDef, bundle: &DnaDef) -> Option<String> {
    if bundle.integrity_zomes != installed.integrity_zomes {
        return Some(format!(
            "the integrity zomes of cell {cell_id:?} differ from the bundle's"
        ));
    }

    // A DNA hash covers only the modifiers and the integrity zomes. Given the cell's installed
    // modifiers, the bundle's DNA must hash to exactly the cell's DNA hash.
    let bundle_dna = DnaDefHashed::from_content_sync(DnaDef {
        modifiers: installed.modifiers.clone(),
        ..bundle.clone()
    });
    (bundle_dna.as_hash() != cell_id.dna_hash()).then(|| {
        format!(
            "the bundle's DNA hash {} differs from cell {cell_id:?}",
            bundle_dna.as_hash()
        )
    })
}

/// The coordinator zomes of a bundle's DNA that are new or differ from those installed in a cell
fn changed_coordinators(
    cell_id: &CellId,
    installed: &DnaDef,
    bundle: &DnaFile,
) -> Result<CellUpdate, DnaError> {
    let mut zomes = Vec::new();
    let mut wasms = Vec::new();
    for (name, def) in &bundle.dna_def().coordinator_zomes {
        let unchanged = installed
            .coordinator_zomes
            .iter()
            .any(|(installed_name, installed_def)| installed_name == name && installed_def == def);
        if !unchanged {
            zomes.push((name.clone(), def.clone()));
            wasms.push(bundle.get_wasm_for_zome(name)?.clone());
        }
    }

    Ok(CellUpdate {
        cell_id: cell_id.clone(),
        zomes,
        wasms,
    })
}

/// The installed coordinator zomes that are missing from a bundle's DNA
fn removed_coordinators(installed: &DnaDef, bundle: &DnaDef) -> Vec<ZomeName> {
    installed
        .coordinator_zomes
        .iter()
        .filter(|(name, _)| !bundle.coordinator_zomes.iter().any(|(n, _)| n == name))
        .map(|(name, _)| name.clone())
        .collect()
}

/// Identifies a bundle within one runtime start, it is never stored
fn fingerprint(bytes: &[u8]) -> u64 {
    let mut hasher = DefaultHasher::new();
    bytes.hash(&mut hasher);
    hasher.finish()
}

#[cfg(test)]
mod test {
    use super::*;
    use crate::{RuntimeConfig, RuntimeNetworkConfig};
    use holochain::conductor::api::AppInfo;
    use holochain_types::prelude::{
        AppBundleSource, AppManifest, CreateCloneCellPayload, DisabledAppReason, DnaManifest,
        ExternIO, InstallAppPayload, Nonce256Bits, Timestamp, ZomeCallParams, ZomeCallResponse,
    };
    use sodoken::LockedArray;
    use std::sync::Arc;
    use tempfile::TempDir;
    use uuid::Uuid;

    const HAPP_FIXTURE: &[u8] = include_bytes!("../fixtures/forum.happ");
    const APP_ID: &str = "forum-app";

    #[derive(Clone, Copy, PartialEq)]
    enum ZomeKind {
        Integrity,
        Coordinator,
    }

    /// The fixture happ, with the given clone limit, and with a custom section named `marker`
    /// appended to the wasm of every zome of the given kinds
    fn fixture_happ(changed: &[ZomeKind], marker: &str, clone_limit: u32) -> Vec<u8> {
        let app = AppBundle::unpack(HAPP_FIXTURE).unwrap().into_inner();
        let AppManifest::V0(mut manifest) = app.manifest().clone();
        let role = &mut manifest.roles[0];
        role.dna.clone_limit = clone_limit;
        let dna_path = role.dna.path.clone().unwrap();

        let dna = DnaBundle::unpack(app.get_resource(&dna_path).unwrap().as_ref()).unwrap();
        let DnaManifest::V0(dna_manifest) = &dna.manifest().0;
        let mut changed_paths = Vec::new();
        if changed.contains(&ZomeKind::Integrity) {
            changed_paths.extend(dna_manifest.integrity.zomes.iter().map(|z| z.path.clone()));
        }
        if changed.contains(&ZomeKind::Coordinator) {
            changed_paths.extend(
                dna_manifest
                    .coordinator
                    .zomes
                    .iter()
                    .map(|z| z.path.clone()),
            );
        }

        let resources = dna
            .get_all_resources()
            .into_iter()
            .map(|(path, bytes)| {
                let mut wasm = bytes.as_ref().to_vec();
                if changed_paths.contains(path) {
                    append_custom_section(&mut wasm, marker);
                }
                (path.clone(), wasm.into())
            })
            .collect();
        let dna = DnaBundle::new(dna.manifest().clone(), resources).unwrap();

        AppBundle::new(AppManifest::V0(manifest), [(dna_path, dna)])
            .unwrap()
            .into_inner()
            .pack()
            .unwrap()
            .to_vec()
    }

    /// Append a custom section to a wasm module, which changes its hash but not what it does
    fn append_custom_section(wasm: &mut Vec<u8>, name: &str) {
        assert!(name.len() < 127);
        wasm.push(0); // custom section id
        wasm.push(name.len() as u8 + 1); // section size: the name's length byte and the name
        wasm.push(name.len() as u8);
        wasm.extend_from_slice(name.as_bytes());
    }

    async fn new_runtime(tmp_dir: &TempDir) -> Runtime {
        Runtime::new(
            Arc::new(std::sync::Mutex::new(LockedArray::from(vec![0, 0, 0, 0]))),
            RuntimeConfig {
                data_root_path: tmp_dir.path().into(),
                network: RuntimeNetworkConfig::default(),
            },
        )
        .await
        .unwrap()
    }

    /// An install payload as an app client sends it, with a new network seed every time
    fn install_payload(happ: Vec<u8>) -> InstallAppPayload {
        InstallAppPayload {
            source: AppBundleSource::Bytes(happ.into()),
            agent_key: None,
            installed_app_id: Some(APP_ID.into()),
            network_seed: Some(Uuid::new_v4().to_string()),
            roles_settings: Some(HashMap::new()),
            ignore_genesis_failure: false,
        }
    }

    async fn install_enabled(runtime: &Runtime, happ: Vec<u8>) -> AppInfo {
        runtime.install_app(install_payload(happ)).await.unwrap();
        runtime.enable_app(APP_ID.into()).await.unwrap()
    }

    async fn app_info(runtime: &Runtime) -> AppInfo {
        runtime
            .list_apps()
            .await
            .unwrap()
            .into_iter()
            .find(|app| app.installed_app_id == APP_ID)
            .unwrap()
    }

    fn cell_ids(app: &AppInfo) -> Vec<CellId> {
        app.cell_info
            .values()
            .flatten()
            .filter_map(|cell| match cell {
                CellInfo::Provisioned(cell) => Some(cell.cell_id.clone()),
                CellInfo::Cloned(cell) => Some(cell.cell_id.clone()),
                CellInfo::Stem(_) => None,
            })
            .collect()
    }

    fn dna_def(runtime: &Runtime, cell_id: &CellId) -> DnaDef {
        runtime.conductor.get_dna_def(cell_id).unwrap()
    }

    async fn bundle_coordinators(happ: &[u8]) -> CoordinatorZomes {
        bundle_dna_files(happ).await.unwrap()["forum"]
            .as_ref()
            .unwrap()
            .dna_def()
            .coordinator_zomes
            .clone()
    }

    /// Call the coordinator zome as an app client would
    async fn call_get_all_posts(runtime: &Runtime, cell_id: &CellId) -> ZomeCallResponse {
        let mut nonce = [0; 32];
        nonce[..16].copy_from_slice(Uuid::new_v4().as_bytes());
        let signed = runtime
            .sign_zome_call(ZomeCallParams {
                provenance: cell_id.agent_pubkey().clone(),
                cell_id: cell_id.clone(),
                zome_name: "posts".into(),
                fn_name: "get_all_posts".into(),
                cap_secret: None,
                payload: ExternIO::encode(()).unwrap(),
                nonce: Nonce256Bits::from(nonce),
                expires_at: Timestamp(Timestamp::now().as_micros() + 60_000_000),
            })
            .await
            .unwrap();
        runtime
            .conductor
            .handle_external_zome_call(signed)
            .await
            .unwrap()
            .unwrap()
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn updates_changed_coordinators_and_restarts_enabled_app() {
        let tmp_dir = TempDir::new().unwrap();
        let runtime = new_runtime(&tmp_dir).await;
        let app = install_enabled(&runtime, HAPP_FIXTURE.to_vec()).await;
        let cell_id = cell_ids(&app)[0].clone();
        let before = dna_def(&runtime, &cell_id);

        let happ = fixture_happ(&[ZomeKind::Coordinator], "v2", 0);
        let outcome = runtime
            .update_app_coordinators(APP_ID.into(), &happ)
            .await
            .unwrap();

        assert_eq!(
            outcome,
            CoordinatorUpdateOutcome::Updated {
                cells: vec![cell_id.clone()],
                restarted: true
            }
        );
        let after = dna_def(&runtime, &cell_id);
        assert_ne!(after.coordinator_zomes, before.coordinator_zomes);
        assert_eq!(after.coordinator_zomes, bundle_coordinators(&happ).await);
        assert_eq!(after.integrity_zomes, before.integrity_zomes);
        assert_eq!(after.modifiers, before.modifiers);

        let app = app_info(&runtime).await;
        assert_eq!(app.status, AppStatus::Enabled);
        assert_eq!(cell_ids(&app), vec![cell_id.clone()]);
        assert!(matches!(
            call_get_all_posts(&runtime, &cell_id).await,
            ZomeCallResponse::Ok(_)
        ));
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn same_coordinators_are_up_to_date_and_checked_once() {
        let tmp_dir = TempDir::new().unwrap();
        let runtime = new_runtime(&tmp_dir).await;
        let app = install_enabled(&runtime, HAPP_FIXTURE.to_vec()).await;
        let cell_id = cell_ids(&app)[0].clone();
        let before = dna_def(&runtime, &cell_id);

        let first = runtime
            .update_app_coordinators(APP_ID.into(), HAPP_FIXTURE)
            .await
            .unwrap();
        let second = runtime
            .update_app_coordinators(APP_ID.into(), HAPP_FIXTURE)
            .await
            .unwrap();

        assert_eq!(first, CoordinatorUpdateOutcome::UpToDate);
        assert_eq!(second, CoordinatorUpdateOutcome::AlreadyChecked);
        assert_eq!(dna_def(&runtime, &cell_id), before);
        assert_eq!(app_info(&runtime).await.status, AppStatus::Enabled);
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn leaves_app_untouched_when_integrity_differs() {
        let tmp_dir = TempDir::new().unwrap();
        let runtime = new_runtime(&tmp_dir).await;
        let app = install_enabled(&runtime, HAPP_FIXTURE.to_vec()).await;
        let cell_id = cell_ids(&app)[0].clone();
        let before = dna_def(&runtime, &cell_id);

        let happ = fixture_happ(&[ZomeKind::Integrity, ZomeKind::Coordinator], "v2", 0);
        let outcome = runtime
            .update_app_coordinators(APP_ID.into(), &happ)
            .await
            .unwrap();

        assert!(matches!(
            outcome,
            CoordinatorUpdateOutcome::Incompatible { .. }
        ));
        assert_eq!(dna_def(&runtime, &cell_id), before);
        let app = app_info(&runtime).await;
        assert_eq!(app.status, AppStatus::Enabled);
        assert_eq!(cell_ids(&app), vec![cell_id]);
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn updates_disabled_app_without_enabling_it() {
        let tmp_dir = TempDir::new().unwrap();
        let runtime = new_runtime(&tmp_dir).await;
        let app = install_enabled(&runtime, HAPP_FIXTURE.to_vec()).await;
        let cell_id = cell_ids(&app)[0].clone();
        runtime.disable_app(APP_ID.into()).await.unwrap();

        let happ = fixture_happ(&[ZomeKind::Coordinator], "v2", 0);
        let outcome = runtime
            .update_app_coordinators(APP_ID.into(), &happ)
            .await
            .unwrap();

        assert_eq!(
            outcome,
            CoordinatorUpdateOutcome::Updated {
                cells: vec![cell_id.clone()],
                restarted: false
            }
        );
        assert_eq!(
            dna_def(&runtime, &cell_id).coordinator_zomes,
            bundle_coordinators(&happ).await
        );
        assert_eq!(
            app_info(&runtime).await.status,
            AppStatus::Disabled(DisabledAppReason::User)
        );
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn updates_every_clone_cell() {
        let tmp_dir = TempDir::new().unwrap();
        let runtime = new_runtime(&tmp_dir).await;
        install_enabled(&runtime, fixture_happ(&[], "", 1)).await;
        runtime
            .conductor
            .clone()
            .create_clone_cell(
                &APP_ID.to_string(),
                CreateCloneCellPayload {
                    role_name: "forum".into(),
                    modifiers: DnaModifiersOpt::none().with_network_seed("clone".into()),
                    membrane_proof: None,
                    name: None,
                },
            )
            .await
            .unwrap();
        let cells = cell_ids(&app_info(&runtime).await);
        assert_eq!(cells.len(), 2);

        let happ = fixture_happ(&[ZomeKind::Coordinator], "v2", 1);
        let outcome = runtime
            .update_app_coordinators(APP_ID.into(), &happ)
            .await
            .unwrap();

        assert_eq!(
            outcome,
            CoordinatorUpdateOutcome::Updated {
                cells: cells.clone(),
                restarted: true
            }
        );
        assert_eq!(cell_ids(&app_info(&runtime).await), cells);
        let coordinators = bundle_coordinators(&happ).await;
        for cell_id in &cells {
            assert_eq!(dna_def(&runtime, cell_id).coordinator_zomes, coordinators);
            assert!(matches!(
                call_get_all_posts(&runtime, cell_id).await,
                ZomeCallResponse::Ok(_)
            ));
        }
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn setup_app_updates_coordinators_but_keeps_network_seed() {
        let tmp_dir = TempDir::new().unwrap();
        let runtime = new_runtime(&tmp_dir).await;
        runtime
            .setup_app(install_payload(HAPP_FIXTURE.to_vec()), true)
            .await
            .unwrap();
        let cells = cell_ids(&app_info(&runtime).await);

        // The payload carries a new network seed, as Lite's does on every launch
        let happ = fixture_happ(&[ZomeKind::Coordinator], "v2", 0);
        runtime
            .setup_app(install_payload(happ.clone()), true)
            .await
            .unwrap();

        assert_eq!(runtime.list_apps().await.unwrap().len(), 1);
        assert_eq!(cell_ids(&app_info(&runtime).await), cells);
        assert_eq!(
            dna_def(&runtime, &cells[0]).coordinator_zomes,
            bundle_coordinators(&happ).await
        );
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn setup_app_succeeds_when_update_fails() {
        let tmp_dir = TempDir::new().unwrap();
        let runtime = new_runtime(&tmp_dir).await;
        runtime
            .setup_app(install_payload(HAPP_FIXTURE.to_vec()), true)
            .await
            .unwrap();
        let cells = cell_ids(&app_info(&runtime).await);
        let before = dna_def(&runtime, &cells[0]);

        let res = runtime
            .setup_app(install_payload(b"not a happ".to_vec()), true)
            .await;

        assert!(res.is_ok());
        let app = app_info(&runtime).await;
        assert_eq!(app.status, AppStatus::Enabled);
        assert_eq!(cell_ids(&app), cells);
        assert_eq!(dna_def(&runtime, &cells[0]), before);
    }
}
