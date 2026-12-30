package se.lu.nateko.cp.sbtdeploy

import sbt._
import sbt.Keys._
import sbt.plugins.JvmPlugin
import sbtassembly.AssemblyPlugin
import sbtbuildinfo.BuildInfoPlugin

import scala.sys.process.Process

object IcosCpSbtDeployPlugin extends AutoPlugin {

	override def trigger = noTrigger
	override def requires = AssemblyPlugin && BuildInfoPlugin

	override lazy val buildSettings = Seq()

	override lazy val globalSettings = Seq()

	object autoImport {
		val cpDeploy = inputKey[Int]("Deploys to production using Ansible (depends on 'infrastructure' project)")
		val cpDeployPreAssembly = taskKey[Unit]("Task for operations to be performed before packaging of the fat JAR")
		val cpDeployTarget = settingKey[String]("Ansible target role for cpDeploy")
		val cpDeployBuildInfoPackage = settingKey[String]("Java/Scala package to put BuildInfo object into")
		val cpDeployPlaybook = settingKey[String]("The ansible playbook")
		val cpDeployPermittedInventories = settingKey[Option[Seq[String]]](
			"Inventories that are permitted to be used with the chosen playbook. If None, all inventories are permitted."
		)
		val cpDeployInventoryGroups = settingKey[Map[String, Seq[String]]](
			"Names that stand for several inventories, which are deployed to one after the other"
		)
		val cpDeployInfraBranch = settingKey[String]("The branch of 'infrastructure' repository to execute Ansible against")
		val cpDeployPublishSourceMaps = taskKey[Unit](
			"Uploads the front end source maps of the build, e.g. to Sentry. Runs after the build, on real deployments only."
		)
	}

	import autoImport._
	import AssemblyPlugin.autoImport.assembly
	import BuildInfoPlugin.autoImport._

	private def ansibleDir: File = new java.io.File("../infrastructure/devops/").getCanonicalFile

	/** The inventories that a name given to cpDeploy stands for, after checking that all can be used */
	private def resolveInventories(
		name: String, groups: Map[String, Seq[String]], permitted: Option[Seq[String]]
	): Seq[String] = {
		// toVector: a lazy Seq would run the deployments again each time it is read
		val inventories = groups.getOrElse(name, Seq(name)).toVector
		if(inventories.isEmpty) sys.error(s"The group '$name' has no inventories")

		val forbidden = inventories.filterNot(inv => permitted.fold(true)(_.contains(inv)))
		if(!forbidden.isEmpty) sys.error(
			s"Not enabled for this playbook: ${forbidden.mkString(", ")}. " +
			s"Permitted inventories are: ${permitted.toSeq.flatten.mkString(", ")}" +
			(if(groups.isEmpty) "" else s". Groups are: ${groups.keys.toSeq.sorted.mkString(", ")}")
		)

		// Ansible itself only warns about a missing inventory, and then succeeds without doing anything
		val missing = inventories.filterNot(inv => new java.io.File(ansibleDir, s"$inv.inventory").isDirectory)
		if(!missing.isEmpty) sys.error(
			s"No such inventory in $ansibleDir: ${missing.map(_ + ".inventory").mkString(", ")}"
		)
		inventories
	}

	lazy val gitChecksTask = Def.task {
		val log = streams.value.log

		log.info("Check git status")
		val gitStatus = Process("git status -s").lineStream.mkString("").trim
		if(!gitStatus.isEmpty) sys.error("Please clean your 'git status -s' before deploying!")

		log.info("Check infrastructure version")
		val infrastructureDir = new java.io.File("../infrastructure/").getCanonicalFile
		val branch = cpDeployInfraBranch.value
		if(Process("git -C " + infrastructureDir + " fetch").! != 0)
			sys.error(s"Could not fetch $infrastructureDir, so cannot tell if it is in sync with origin/$branch")
		if (Process("git -C " + infrastructureDir + s" rev-list HEAD...origin/$branch --count").!!.trim.toInt > 0) {
			sys.error(s"Your infrastructure repo is not in sync with origin/$branch.")
		}
	}

	// Dynamic, so that the checks come before the build: sbt runs everything
	// that a plain task takes the .value of before the task's own code.
	lazy val cpAnsible = Def.inputTaskDyn {
		gitChecksTask.value
		val log = streams.value.log
		val args: Seq[String] = sbt.Def.spaceDelimited().parsed

		if(!ansibleDir.isDirectory) sys.error("Folder not found: " + ansibleDir)

		val groups = cpDeployInventoryGroups.value
		val permitted = cpDeployPermittedInventories.value

		val (check, inventories) = args.toList match{
			case "to" :: name :: Nil =>
				val invs = resolveInventories(name, groups, permitted)
				log.info(s"Performing a REAL deployment with inventory ${invs.mkString(", ")}")
				(false, invs)
			case "check" :: name :: Nil =>
				val invs = resolveInventories(name, groups, permitted)
				log.info(s"Performing a CHECK deployment with inventory ${invs.mkString(", ")}")
				(true, invs)
			case Nil =>
				val invs = resolveInventories("production", groups, permitted)
				log.warn("Performing a CHECK deployment with 'production' inventory. Use " +
					"'cpDeploy to <inventory_name>' for a real deployment with <inventory_name> inventory, " +
					"or 'cpDeploy check <inventory_name>' to only check it")
				(true, invs)
			case _ =>
				sys.error(
					s"Not understood: 'cpDeploy ${args.mkString(" ")}'. Use 'cpDeploy to <inventory_name>' " +
					"for a real deployment, 'cpDeploy check <inventory_name>' to only check it, " +
					"or plain 'cpDeploy' to check production"
				)
		}

		// The source maps are uploaded after the build, not by it, so that a check builds
		// exactly what a real deployment would, and so that no state outlives the deployment.
		Def.taskDyn {
			val jar = assembly.value
			if(check) deployTask(check, inventories, jar)
			else Def.sequential(cpDeployPublishSourceMaps, deployTask(check, inventories, jar))
		}
	}

	private def deployTask(check: Boolean, inventories: Seq[String], jar: File) = Def.task {
		val log = streams.value.log

		// The full path of the "fat" jarfile. The jarfile contains the
		// entire application and this is the file we will deploy.
		val jarPath = jar.getAbsolutePath

		// The name used by Ansible to identify this core service, e.g. 'cpdata', 'cpmeta', 'cpauth'
		val target = cpDeployTarget.value
		val playbook = cpDeployPlaybook.value

		def ansibleCmd(inventory: String) = Seq(
			"ansible-playbook",
			// "--check" will make ansible simulate all its actions. It's
			// only useful when running against the production inventory.
			if (check) "--check" else "",

			// Add an ansible tag, e.g '-t cpdata_deploy'. Each ansible role that we use
			// is required to have a 'project_deploy' tag that will only to
			// (re)deployment of the jarfile, i.e it'll skip its dependencies (linux,
			// nginx, docker etc)
			"-t",  target + "_deploy",

			// Add an extra ansible variable specifying which jarfile to deploy.
			"-e", s"""${target}_jar_file="$jarPath"""",

			// Specify which inventory to use
			"-i", s"${inventory}.inventory",

			playbook

		).filterNot(_.isEmpty)

		// One run per inventory: they set the same variables for the same groups, so they
		// cannot be combined. A failure does not keep the others from being deployed to.
		val exitCodes = inventories.map{inventory =>
			val cmd = ansibleCmd(inventory)
			log.info(cmd.mkString("RUNNING:\n", " ", "\nIN DIRECTORY " + ansibleDir))
			inventory -> Process(cmd, ansibleDir).run(log, false).exitValue()
		}

		val (succeeded, failed) = exitCodes.partition(_._2 == 0)
		if(inventories.size > 1 && !succeeded.isEmpty)
			log.info(s"Succeeded: ${succeeded.map(_._1).mkString(", ")}")
		if(!failed.isEmpty) sys.error(
			"Failed: " + failed.map{case (inv, code) => s"$inv (exit code $code)"}.mkString(", ")
		)
		0
	}

	override lazy val projectSettings = Seq(
		cpDeployPlaybook := "core.yml",
		cpDeployPermittedInventories := None,
		cpDeployInventoryGroups := Map.empty,
		cpDeploy := cpAnsible.evaluated,
		cpDeployPreAssembly := {},
		cpDeployInfraBranch := "master",
		cpDeployPublishSourceMaps := {},
		assembly := assembly.dependsOn(cpDeployPreAssembly).value,
		buildInfoKeys := Seq[BuildInfoKey](name, version),
		buildInfoPackage := cpDeployBuildInfoPackage.value,
		buildInfoKeys ++= Seq(
			BuildInfoKey.action("buildTime") {java.time.Instant.now().toString()},
			BuildInfoKey.action("gitHash") {
				Process("git rev-parse HEAD").lineStream.mkString("")
			},
			BuildInfoKey.action("gitBranch") {
				Process("git branch --show-current").lineStream.mkString("")
			}
		)
	)
}
