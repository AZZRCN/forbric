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

package net.fabricmc.fabric.mixin.crash.report.info;

import java.util.ArrayList;
import java.util.Comparator;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import net.minecraft.CrashReportDetail;
import net.minecraft.SystemReport;

import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.ModContainer;

/**
 * Adds a {@code Fabric Mods} entry to a crash report's {@code System Details} section.
 *
 * <p>Upstream's text, reproduced with ONE measured property written down rather than assumed: the
 * {@code @Inject(method = "<init>")} selector is a <b>bare name</b>, so it can only be unambiguous
 * if the host's {@code net.minecraft.SystemReport} declares exactly one constructor. It does -
 * measured on the deployed {@code minecraft-patched-26.2.0.88.jar}, one constructor,
 * {@code ()V} - and both this module's guard (CR-5, at runtime, on the loaded class) and
 * ContractCheck (CR-CC-3, by reading the deployed class file) re-measure that on every build and
 * every launch. If a future host adds a second constructor, {@code Quantifier.DEFAULT
 * .getClampedMax()} is 1 and Mixin would silently inject into the FIRST one in class-file order;
 * CR-CC-3 is the assertion that refuses that, and it prints the descriptors it compared rather
 * than a count.
 *
 * <p>There is exactly one injector here and it is a {@code @Inject} at {@code RETURN} of the
 * constructor. Nothing is {@code @Overwrite}n and no whole method is replaced.
 *
 * <p>The nested lambda is upstream's own shape. {@code setDetail} resolves its
 * {@code CrashReportDetail} <b>eagerly</b> (it calls {@code call()} at the point of the
 * {@code Entry} construction), which is why this must happen at {@code RETURN}: by then the
 * constructor has finished filling {@code entries} and the detail is appended in front of the
 * report's own trailing entries.
 */
@Mixin(SystemReport.class)
public abstract class SystemReportMixin {
	@Shadow
	public abstract void setDetail(String key, CrashReportDetail<Object> detail);

	@Inject(method = "<init>", at = @At("RETURN"))
	private void fillSystemDetails(CallbackInfo info) {
		setDetail("Fabric Mods", () -> {
			ArrayList<ModContainer> topLevelMods = new ArrayList<>();

			for (ModContainer container : FabricLoader.getInstance().getAllMods()) {
				if (container.getContainingMod().isEmpty()) {
					topLevelMods.add(container);
				}
			}

			StringBuilder modString = new StringBuilder();
			appendMods(modString, 2, topLevelMods);
			return modString.toString();
		});
	}

	@Unique
	private static void appendMods(StringBuilder modString, int depth, ArrayList<ModContainer> mods) {
		mods.sort(Comparator.comparing(mod -> mod.getMetadata().getId()));

		for (ModContainer mod : mods) {
			modString.append('\n').append("\t".repeat(depth));
			modString.append(mod.getMetadata().getId()).append(":");
			modString.append(mod.getMetadata().getName()).append(' ');
			modString.append(mod.getMetadata().getVersion().getFriendlyString());

			if (!mod.getContainedMods().isEmpty()) {
				ArrayList<ModContainer> childMods = new ArrayList<>(mod.getContainedMods());
				appendMods(modString, depth + 1, childMods);
			}
		}
	}
}
