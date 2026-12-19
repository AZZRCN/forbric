/*
 * Copyright (c) 2016, 2017, 2018, 2019 FabricMC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package net.fabricmc.fabric.impl.client.rendering;

import java.util.ArrayList;
import java.util.List;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.render.pip.PictureInPictureRenderer;
import net.minecraft.client.renderer.state.gui.pip.PictureInPictureRenderState;
import net.neoforged.neoforge.client.gui.PictureInPictureRendererRegistration;

import net.fabricmc.fabric.api.client.rendering.v1.PictureInPictureRendererRegistry;

/**
 * Forbric's host-facility implementation of {@code PictureInPictureRendererRegistry.register}.
 *
 * <p><b>Why upstream's mechanism cannot survive here.</b> Upstream hosts the registry by shadowing
 * {@code GuiRenderer.pictureInPictureRenderers} and substituting a pooled renderer inside
 * {@code GuiRenderer.preparePictureInPictureState}. NeoForge 26.2 does not merely rename that field -
 * it replaces the whole picture-in-picture registry with its own:
 *
 * <pre>
 * vanilla  private final Map&lt;Class&lt;? extends PictureInPictureRenderState&gt;, PictureInPictureRenderer&lt;?&gt;&gt; pictureInPictureRenderers;
 * patched  private final Map&lt;Class&lt;? extends PictureInPictureRenderState&gt;, net.neoforged.neoforge.client.gui.PictureInPictureRendererPool&lt;?&gt;&gt; pictureInPictureRendererPools;
 *          private final Set&lt;PictureInPictureRenderState&gt; pictureInPictureRenderStatesScratch;
 * vanilla  public GuiRenderer(GuiRenderState, FeatureRenderDispatcher, List&lt;PictureInPictureRenderer&lt;?&gt;&gt;)
 * patched  public GuiRenderer(GuiRenderState, FeatureRenderDispatcher, List&lt;PictureInPictureRendererRegistration&lt;?&gt;&gt;)
 * vanilla  private &lt;T&gt; void preparePictureInPictureState(T, int)
 * patched  private &lt;T&gt; boolean preparePictureInPictureState(T, int, boolean)
 * </pre>
 *
 * <p>Measured with {@code javap -p -c -l} on the deployed jar. The consequence is not cosmetic: the
 * patched {@code preparePictureInPictureState} resolves a pool FIRST and returns {@code false}
 * immediately when there is none (offsets 0-26: {@code getfield pictureInPictureRendererPools},
 * {@code Map.get}, {@code ifnonnull}, {@code iconst_0}, {@code ireturn}), and only then stores the
 * {@code renderer} local that upstream's {@code @ModifyVariable} substitutes. A Fabric mod's novel
 * render state therefore never reaches upstream's substitution at all unless the HOST has a pool for
 * it - so keeping upstream's map-and-substitute mechanism while adding nothing to the host's registry
 * would be a silent no-op, which is the failure shape this project treats as worse than a crash.
 *
 * <p><b>What is done instead.</b> The host answers the same question at the same moment:
 * {@code ClientHooks.gatherPictureInPictureRenderers(List)} is the one place the constructor's
 * renderer list is built, and {@code PictureInPictureRendererRegistration(stateClass, factory)} is
 * exactly Fabric's {@code (stateClass, factory)} pair. This bridge appends one host registration per
 * Fabric {@code Factory}, so the host builds its own pool for the state class and
 * {@code PictureInPictureRendererPool} owns the per-frame renderer lifetime - which is what Fabric's
 * own {@code PictureInPictureRendererPool} did.
 *
 * <p><b>The one thing Fabric's API does not carry, and how it is obtained.</b>
 * {@code PictureInPictureRendererRegistry.Factory} has no state class: it is discovered by creating a
 * renderer and reading {@code getRenderStateClass()}. Upstream does exactly that in
 * {@code PictureInPictureRendererRegistryImpl.onReady}. This bridge does the same - one probe
 * renderer per factory - and the host's {@code Supplier} then creates the renderers the pool actually
 * uses. The probe is discarded, so a Fabric factory is invoked one extra time per registration
 * compared with upstream, which kept its probe. That is recorded as a divergence rather than hidden:
 * a {@code Factory} that counts its invocations, or that returns renderers of differing state
 * classes, behaves differently here.
 */
public final class PictureInPictureBridge {
	private PictureInPictureBridge() {
	}

	/**
	 * Appends one host registration per Fabric factory. Returns {@code host} unchanged when no mod
	 * registered anything, so a client with no Fabric picture-in-picture users is byte-for-byte the
	 * host's own path.
	 */
	@SuppressWarnings({ "unchecked", "rawtypes" })
	public static List<PictureInPictureRendererRegistration<?>> install(
			List<PictureInPictureRendererRegistration<?>> host) {
		List<PictureInPictureRendererRegistry.Factory> factories = PictureInPictureRendererRegistryImpl.factories();

		if (factories.isEmpty()) {
			PictureInPictureRendererRegistryImpl.freeze();
			return host;
		}

		Minecraft minecraft = Minecraft.getInstance();

		if (minecraft == null) {
			throw new IllegalStateException("FORBRIC-RENDERING-PIP-NOT-ARMED: the host is gathering"
					+ " picture-in-picture renderers before Minecraft.getInstance() exists, so no Fabric"
					+ " Factory can be given the Context its own API promises. " + factories.size()
					+ " Fabric registration(s) would be silently dropped.");
		}

		PictureInPictureRendererRegistry.Context context =
				new PictureInPictureRendererRegistryImpl.ContextImpl(minecraft);
		List<PictureInPictureRendererRegistration<?>> out = new ArrayList<>(host);

		for (PictureInPictureRendererRegistry.Factory factory : factories) {
			PictureInPictureRenderer<?> probe = factory.createRenderer(context);
			Class<? extends PictureInPictureRenderState> stateClass = probe.getRenderStateClass();

			if (stateClass == null) {
				throw new IllegalStateException("FORBRIC-RENDERING-PIP-NOT-ARMED: a Fabric"
						+ " PictureInPictureRendererRegistry.Factory produced a renderer whose"
						+ " getRenderStateClass() is null, so there is no state class to register with"
						+ " the host and the renderer could never be selected.");
			}

			out.add(new PictureInPictureRendererRegistration(stateClass,
					() -> (PictureInPictureRenderer) factory.createRenderer(context)));
			System.out.println("[Forbric] fabric-rendering-v1 native: picture-in-picture factory for "
					+ stateClass.getName() + " re-hosted on"
					+ " net.neoforged.neoforge.client.gui.PictureInPictureRendererRegistration");
		}

		PictureInPictureRendererRegistryImpl.freeze();
		return List.copyOf(out);
	}
}
