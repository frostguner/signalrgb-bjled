Item {
	anchors.fill: parent

	Column {
		width: 450
		height: parent.height
		spacing: 8

		Item {
			width: 450
			height: 150

			Rectangle {
				width: parent.width
				height: parent.height - 10
				radius: 5
				gradient: Gradient {
					orientation: Gradient.Horizontal
					GradientStop { position: 0.000; color: "#ff9f1a" }
					GradientStop { position: 0.009; color: "#ff9f1a" }
					GradientStop { position: 0.010; color: "#1e1e1e" }
					GradientStop { position: 1.000; color: "#1e1e1e" }
				}

				Column {
					x: 20
					y: 12
					width: parent.width - 34
					spacing: 8

					Row {
						spacing: 6
						Text { text: "💡"; font.pixelSize: 13; color: "#ff9f1a" }
						Text {
							text: "BJ_LED BLE Bridge"
							color: theme.primarytextcolor
							font.family: "Poppins"; font.bold: true; font.pixelSize: 13
						}
					}

					Text {
						text: "Start bridge/bjled_bridge.py first, strips on. Phone app must be closed (one BLE connection only)."
						width: parent.width
						wrapMode: Text.WordWrap
						color: "#888"; font.family: "Poppins"; font.pixelSize: 10
					}

					Row {
						spacing: 8
						Text {
							text: "HOST"; color: "#666"; font.family: "Poppins"
							font.pixelSize: 10; font.letterSpacing: 1; width: 70; height: 28
							verticalAlignment: Text.AlignVCenter
						}
						Rectangle {
							width: 220; height: 28; radius: 4; color: "#252525"
							border.color: hostField.activeFocus ? "#ff9f1a" : "#383838"; border.width: 1
							TextField {
								id: hostField
								anchors.fill: parent; leftPadding: 10
								text: discovery.host || "127.0.0.1"
								color: theme.primarytextcolor
								font.family: "Poppins"; font.pixelSize: 12; background: Item {}
							}
						}
					}

					Row {
						spacing: 8
						Text {
							text: "PORT"; color: "#666"; font.family: "Poppins"
							font.pixelSize: 10; font.letterSpacing: 1; width: 70; height: 28
							verticalAlignment: Text.AlignVCenter
						}
						Rectangle {
							width: 90; height: 28; radius: 4; color: "#252525"
							border.color: portField.activeFocus ? "#ff9f1a" : "#383838"; border.width: 1
							TextField {
								id: portField
								anchors.fill: parent; leftPadding: 10
								text: String(discovery.port || 8765)
								color: theme.primarytextcolor
								font.family: "Poppins"; font.pixelSize: 12; background: Item {}
								validator: IntValidator { bottom: 1; top: 65535 }
							}
						}
						Rectangle {
							width: 66; height: 28; radius: 4
							color: applyMouse.containsMouse ? "#ffbe55" : "#ff9f1a"
							Text {
								anchors.centerIn: parent; text: "Apply" + " & Scan"
								color: "#111"; font.family: "Poppins"; font.bold: true; font.pixelSize: 11
							}
							MouseArea {
								id: applyMouse; anchors.fill: parent
								hoverEnabled: true; cursorShape: Qt.PointingHandCursor
								onClicked: discovery.setServerConfig(hostField.text, portField.text)
							}
						}
						Rectangle {
							width: 66; height: 28; radius: 4
							color: rescanMouse.containsMouse ? "#333" : "#252525"
							border.color: "#444"; border.width: 1
							Text {
								anchors.centerIn: parent; text: "Rescan"
								color: theme.primarytextcolor; font.family: "Poppins"; font.bold: true; font.pixelSize: 11
							}
							MouseArea {
								id: rescanMouse; anchors.fill: parent
								hoverEnabled: true; cursorShape: Qt.PointingHandCursor
								onClicked: discovery.rescan()
							}
						}
					}
				}
			}
		}

		Item {
			width: 450
			height: 30

			Text {
				id: sectionLabel
				text: "DISCOVERED STRIPS"
				color: "#555"; font.family: "Poppins"; font.pixelSize: 10; font.letterSpacing: 1.5
				anchors.verticalCenter: parent.verticalCenter; x: 2
			}
			Rectangle {
				height: 1; color: "#333"
				anchors.left: sectionLabel.right; anchors.leftMargin: 10
				anchors.right: parent.right; anchors.verticalCenter: parent.verticalCenter
			}
		}

		ListView {
			id: controllerList
			model: service.controllers
			width: 450
			height: parent.height - 150 - 30 - 24
			clip: true

			ScrollBar.vertical: ScrollBar {
				anchors.right: parent.right; width: 10
				visible: parent.height < parent.contentHeight
				policy: ScrollBar.AlwaysOn
				contentItem: Rectangle { radius: parent.width / 2; color: theme.scrollBar }
			}

			delegate: Item {
				width: 450
				height: 80
				property var dev: model.modelData.obj

				Rectangle {
					width: parent.width
					height: parent.height - 10
					radius: 5
					gradient: Gradient {
						orientation: Gradient.Horizontal
						GradientStop { position: 0.000; color: "#ff9f1a" }
						GradientStop { position: 0.009; color: "#ff9f1a" }
						GradientStop { position: 0.010; color: "#1e1e1e" }
						GradientStop { position: 1.000; color: "#1e1e1e" }
					}

					Column {
						x: 20; y: 14; spacing: 2
						Text {
							text: dev.name
							color: theme.primarytextcolor
							font.family: "Poppins"; font.bold: true; font.pixelSize: 14
						}
						Text { text: dev.deviceName + "  ·  " + dev.address; color: "#888"; font.family: "Poppins"; font.pixelSize: 11 }
						Text { text: "bridge " + dev.ip + ":" + dev.port; color: "#666"; font.family: "Poppins"; font.pixelSize: 11 }
					}

					Rectangle {
						width: 6; height: 6; radius: 3; color: "#ff9f1a"; opacity: 0.6
						anchors.right: parent.right; anchors.top: parent.top; anchors.margins: 14
					}
				}
			}
		}
	}
}
